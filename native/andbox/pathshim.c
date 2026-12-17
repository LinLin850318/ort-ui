/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * pathshim —— 用 LD_PRELOAD 做路径改写，替代 ptrace。
 *
 * 为什么换：nexec 以前靠 ptrace 逐条拦 syscall 改路径，一个 tracer 盯一个
 * guest 进程。guest 一多（zygote fork 几十上百个 app）ptrace 的上下文切换
 * 就把 CPU 吃满了，而且 fork 风暴时 tracer 成为串行瓶颈。iDroid 能并发几百
 * 个进程，靠的也是"每进程只是普通 Linux 进程"，不是每进程一个 tracer。
 *
 * 这里把「/system、/vendor、… 指向盒子根」做成用户态库：每条路径级 API
 * 进来先把前缀换成 $ORTUI_ROOT，再调真正的 libc。几百个进程也只是各自
 * 多做一次字符串拼接。
 *
 * 规则：只有 guest 关心的绝对路径才重写，其余（含宿主的 /proc/self 等）
 * 原样透传，避免把 loader 自己坑掉。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <dirent.h>
#include <sys/stat.h>
#include <limits.h>

static char g_root[PATH_MAX];
static int g_on;

__attribute__((constructor)) static void pathshim_init(void)
{
    const char *r = getenv("ORTUI_ROOT");
    if (r && *r) {
        snprintf(g_root, sizeof g_root, "%s", r);
        size_t n = strlen(g_root);
        while (n > 1 && g_root[n - 1] == '/') g_root[--n] = 0;
        g_on = 1;
    }
}

/* guest 真正会碰的那些根；顺序按命中率排 */
static const char *kPrefixes[] = {
    "/system", "/system_ext", "/vendor", "/product", "/odm", "/apex",
    "/linkerconfig", "/data", "/dev/socket", "/dev/__properties__",
    "/init.environ.rc", "/init.rc", "/init.", "/default.prop",
    "/proc/cmdline", "/proc/version", "/proc/cpuinfo", "/proc/meminfo",
    "/proc/stat", "/proc/mounts", "/proc/filesystems", "/proc/sys",
    "/sys", "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib64",
    NULL
};

static int needs_rewrite(const char *p)
{
    if (!g_on || !p || p[0] != '/') return 0;
    for (int i = 0; kPrefixes[i]; i++) {
        size_t n = strlen(kPrefixes[i]);
        if (strncmp(p, kPrefixes[i], n) == 0) return 1;
    }
    return 0;
}

/* 返回重写后的路径；不需要重写时原样返回 p。buf 由调用方提供。 */
static const char *rw(const char *p, char *buf, size_t cap)
{
    if (!needs_rewrite(p)) return p;
    int n = snprintf(buf, cap, "%s%s", g_root, p);
    if (n <= 0 || (size_t)n >= cap) return p;
    return buf;
}

#define REAL(name) \
    static __typeof__(name) *real_##name; \
    if (!real_##name) real_##name = (__typeof__(name) *)dlsym(RTLD_NEXT, #name);

/* ---------------- 文件 ---------------- */
int open(const char *path, int flags, ...)
{
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap); }
    char b[PATH_MAX];
    REAL(open);
    return real_open(rw(path, b, sizeof b), flags, mode);
}

int open64(const char *path, int flags, ...)
{
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap); }
    char b[PATH_MAX];
    REAL(open64);
    return real_open64(rw(path, b, sizeof b), flags, mode);
}

int openat(int dirfd, const char *path, int flags, ...)
{
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list ap; va_start(ap, flags); mode = (mode_t)va_arg(ap, int); va_end(ap); }
    char b[PATH_MAX];
    REAL(openat);
    if (path && path[0] == '/') dirfd = AT_FDCWD;
    return real_openat(dirfd, rw(path, b, sizeof b), flags, mode);
}

FILE *fopen(const char *path, const char *mode)
{
    char b[PATH_MAX];
    REAL(fopen);
    return real_fopen(rw(path, b, sizeof b), mode);
}

FILE *fopen64(const char *path, const char *mode)
{
    char b[PATH_MAX];
    REAL(fopen64);
    return real_fopen64(rw(path, b, sizeof b), mode);
}

int stat(const char *path, struct stat *st)
{
    char b[PATH_MAX];
    REAL(stat);
    return real_stat(rw(path, b, sizeof b), st);
}

int lstat(const char *path, struct stat *st)
{
    char b[PATH_MAX];
    REAL(lstat);
    return real_lstat(rw(path, b, sizeof b), st);
}

int stat64(const char *path, struct stat64 *st)
{
    char b[PATH_MAX];
    REAL(stat64);
    return real_stat64(rw(path, b, sizeof b), st);
}

int lstat64(const char *path, struct stat64 *st)
{
    char b[PATH_MAX];
    REAL(lstat64);
    return real_lstat64(rw(path, b, sizeof b), st);
}

int access(const char *path, int mode)
{
    char b[PATH_MAX];
    REAL(access);
    return real_access(rw(path, b, sizeof b), mode);
}

int faccessat(int dirfd, const char *path, int mode, int flags)
{
    char b[PATH_MAX];
    REAL(faccessat);
    if (path && path[0] == '/') dirfd = AT_FDCWD;
    return real_faccessat(dirfd, rw(path, b, sizeof b), mode, flags);
}

ssize_t readlink(const char *path, char *buf, size_t n)
{
    char b[PATH_MAX];
    REAL(readlink);
    return real_readlink(rw(path, b, sizeof b), buf, n);
}

DIR *opendir(const char *path)
{
    char b[PATH_MAX];
    REAL(opendir);
    return real_opendir(rw(path, b, sizeof b));
}

int mkdir(const char *path, mode_t mode)
{
    char b[PATH_MAX];
    REAL(mkdir);
    return real_mkdir(rw(path, b, sizeof b), mode);
}

int unlink(const char *path)
{
    char b[PATH_MAX];
    REAL(unlink);
    return real_unlink(rw(path, b, sizeof b));
}

int rename(const char *a, const char *b2)
{
    char ba[PATH_MAX], bb[PATH_MAX];
    REAL(rename);
    return real_rename(rw(a, ba, sizeof ba), rw(b2, bb, sizeof bb));
}

char *realpath(const char *path, char *out)
{
    char b[PATH_MAX];
    REAL(realpath);
    return real_realpath(rw(path, b, sizeof b), out);
}

/* ---------------- exec ---------------- */
int execve(const char *path, char *const argv[], char *const envp[])
{
    char b[PATH_MAX];
    REAL(execve);
    return real_execve(rw(path, b, sizeof b), argv, envp);
}

int execv(const char *path, char *const argv[])
{
    char b[PATH_MAX];
    REAL(execv);
    return real_execv(rw(path, b, sizeof b), argv);
}
