/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * ashmem_shim —— guest 侧的匿名共享内存。
 *
 * Android 的 ashmem 是内核里的 /dev/ashmem 驱动；容器里打不开，改用 memfd_create，
 * 语义对得上（匿名、可 mmap、可传 fd、大小固定）。guest 的 SurfaceFlinger 分配
 * 图形缓冲、app 传 Binder 大对象都走它。
 *
 * 编译成 .so，放进盒子的 system/lib64/，由 init 写进 LD_PRELOAD。
 */
#define _GNU_SOURCE
#include <stdarg.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/ioctl.h>
#include <linux/memfd.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

static int memfd_new(const char *name, size_t size)
{
    int fd = (int)syscall(319 /* memfd_create (aarch64/x86_64 同为 319) */, name ? name : "ashmem", MFD_CLOEXEC);
    if (fd < 0) {
        /* 老内核兜底：用 /dev/shm 下的临时文件 */
        char path[128];
        snprintf(path, sizeof path, "/dev/shm/ashmem-%d", (int)getpid());
        fd = open(path, O_RDWR | O_CREAT | O_EXCL, 0600);
        if (fd >= 0) unlink(path);
    }
    if (fd < 0) return -1;
    if (size && ftruncate(fd, (off_t)size) != 0) { close(fd); return -1; }
    return fd;
}

int ashmem_create_region(const char *name, size_t size)
{
    return memfd_new(name, size);
}

int ashmem_set_prot_region(int fd, int prot)
{
    (void)fd; (void)prot;
    return 0;   /* memfd 没有单独的 prot 概念，mmap 时按需给 */
}

int ashmem_pin_region(int fd, size_t offset, size_t len)
{
    (void)fd; (void)offset; (void)len;
    return 0;   /* memfd 不会被回收，pin 是空操作 */
}

int ashmem_unpin_region(int fd, size_t offset, size_t len)
{
    (void)fd; (void)offset; (void)len;
    return 0;
}

int ashmem_get_size_region(int fd)
{
    off_t end = lseek(fd, 0, SEEK_END);
    if (end < 0) return -1;
    return (int)end;
}

/* 部分 Android 代码直接打开 /dev/ashmem 再 ioctl，这里把 open 也接住 */
int __andbox_ashmem_open(const char *path, int flags, mode_t mode)
{
    (void)flags; (void)mode;
    if (path && strstr(path, "ashmem")) return memfd_new("ashmem", 0);
    return -1;
}

/* ------------------------------------------------------------------
 * 设备级兼容：guest 里除了调 ashmem_create_region()，还有大量直接
 * open("/dev/ashmem") + ioctl 的代码（libui 的 GraphicBuffer、老的
 * BufferQueue、Surface 的 Gralloc 路径）。宿主没有这个节点，所以要
 * 把 open 和整套 ASHMEM_* ioctl 都接住，映射到 memfd 上。
 *
 * 命令字按低 8 位（'a'）匹配，避开 _IOW/_IOR 大小位在 32/64 位下的差异。
 * ------------------------------------------------------------------ */
#define ASHMEM_NAME_LEN 256

static char g_name[ASHMEM_NAME_LEN] = "ashmem";

static int is_ashmem_cmd(unsigned long req)
{
    return ((req >> 8) & 0xff) == 'a' && req != 0;
}

static int ashmem_ioctl(int fd, unsigned long req, void *arg)
{
    unsigned nr = req & 0xff;
    switch (nr) {
    case 1:   /* ASHMEM_SET_NAME */
        if (arg) { snprintf(g_name, sizeof g_name, "%s", (const char *)arg); }
        return 0;
    case 2:   /* ASHMEM_GET_NAME */
        if (arg) snprintf((char *)arg, ASHMEM_NAME_LEN, "%s", g_name);
        return 0;
    case 3: { /* ASHMEM_SET_SIZE */
        size_t sz = arg ? *(size_t *)arg : 0;
        if (sz == 0) return -1;
        if (ftruncate(fd, (off_t)sz) != 0) return -1;
        return 0;
    }
    case 4: { /* ASHMEM_GET_SIZE */
        off_t e = lseek(fd, 0, SEEK_END);
        return e < 0 ? -1 : (int)e;
    }
    case 5:   /* SET_PROT_MASK */
    case 6:   /* GET_PROT_MASK */
    case 7:   /* PIN */
    case 8:   /* UNPIN */
    case 10:  /* PURGE_ALL_CACHES */
        return 0;
    case 9:   /* GET_PIN_STATUS */
        return 0;
    default:
        return 0;
    }
}

/* open / openat / ioctl 覆盖。只在路径命中 /dev/ashmem 时接管。 */
static int looks_ashmem(const char *p)
{
    return p && strstr(p, "ashmem");
}

#if defined(__ANDROID__)
int open(const char *path, int flags, ...)
#else
int open(const char *path, int flags, ...)
#endif
{
    va_list ap; va_start(ap, flags);
    mode_t mode = (flags & O_CREAT) ? (mode_t)va_arg(ap, int) : 0;
    va_end(ap);
    if (looks_ashmem(path)) return memfd_new("ashmem", 0);
    static int (*real)(const char *, int, ...);
    if (!real) real = dlsym(RTLD_NEXT, "open");
    return real(path, flags, mode);
}

int openat(int dirfd, const char *path, int flags, ...)
{
    va_list ap; va_start(ap, flags);
    mode_t mode = (flags & O_CREAT) ? (mode_t)va_arg(ap, int) : 0;
    va_end(ap);
    if (looks_ashmem(path)) return memfd_new("ashmem", 0);
    static int (*real)(int, const char *, int, ...);
    if (!real) real = dlsym(RTLD_NEXT, "openat");
    return real(dirfd, path, flags, mode);
}

static int ashmem_ioctl_entry(int fd, unsigned long req, void *arg)
{
    if (is_ashmem_cmd(req)) return ashmem_ioctl(fd, req, arg);
    static int (*real)(int, unsigned long, void *);
    if (!real) real = dlsym(RTLD_NEXT, "ioctl");
    return real ? real(fd, req, arg) : -1;
}

#if defined(__ANDROID__)
int ioctl(int fd, int req, ...)
{
    va_list ap; va_start(ap, req); void *a = va_arg(ap, void *); va_end(ap);
    return ashmem_ioctl_entry(fd, (unsigned long)(unsigned int)req, a);
}
#else
int ioctl(int fd, unsigned long req, ...)
{
    va_list ap; va_start(ap, req); void *a = va_arg(ap, void *); va_end(ap);
    return ashmem_ioctl_entry(fd, req, a);
}
#endif
