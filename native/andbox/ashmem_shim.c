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