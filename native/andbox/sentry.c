/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * sentry —— seccomp 用户态通知（USER_NOTIF）系统调用代答层。
 *
 * 对标 AndVM 日志里的 isolation=sentry：不 ptrace（慢、停住全部线程），
 * 而是子进程装一条 BPF 过滤器，把带路径的系统调用以 SECCOMP_RET_USER_NOTIF
 * 交给监督进程；监督进程在盒子里查/改路径后，用 ADDFD 或内核结构回写的方式
 * 把结果还回去。过滤器随 fork/exec 继承，客机自己拉起的服务自动被接管。
 *
 * 用法：
 *   sentry --root <盒子根> [--stats] -- /bin/cat /system/hello.txt
 * 环境：
 *   SENTRY_TRACE=1 打印每次代答
 *
 * 覆盖：openat（ADDFD 注入 fd）、newfstatat/statx/faccessat/faccessat2/
 * readlinkat/readlink/access 代答；openat2 返回 -ENOSYS 让调用方退回 openat。
 * execve 不在拦截范围（代答换不了映像），由监督进程自己 exec 客机入口。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <stdint.h>
#include <stddef.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <limits.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <linux/audit.h>
#if defined(__x86_64__)
#define AUDIT_ARCH_CURRENT AUDIT_ARCH_X86_64
#elif defined(__aarch64__)
#define AUDIT_ARCH_CURRENT AUDIT_ARCH_AARCH64
#endif
#include <linux/filter.h>
#include <linux/seccomp.h>

/* 内核头里不一定齐，自己补。 */
#ifndef SECCOMP_FILTER_FLAG_NEW_LISTENER
#define SECCOMP_FILTER_FLAG_NEW_LISTENER 0x8
#endif
#ifndef SECCOMP_RET_USER_NOTIF
#define SECCOMP_RET_USER_NOTIF 0x7fc00000U
#endif
#ifndef SECCOMP_IOCTL_NOTIF_RECV
#define SECCOMP_IOCTL_NOTIF_RECV _IOWR('!', 0, struct seccomp_notif)
#endif
#ifndef SECCOMP_IOCTL_NOTIF_SEND
#define SECCOMP_IOCTL_NOTIF_SEND _IOWR('!', 1, struct seccomp_notif_resp)
#endif
#ifndef SECCOMP_IOCTL_NOTIF_ADDFD
#define SECCOMP_IOCTL_NOTIF_ADDFD _IOW('!', 5, struct seccomp_notif_addfd)
#endif
#ifndef SECCOMP_USER_NOTIF_FLAG_CONTINUE
#define SECCOMP_USER_NOTIF_FLAG_CONTINUE (1UL << 0)
#endif
#ifndef SECCOMP_ADDFD_FLAG_SEND
#define SECCOMP_ADDFD_FLAG_SEND (1U << 1)
#endif

struct sentry_notif {
    uint64_t id;
    uint32_t pid;
    uint32_t flags;
    struct seccomp_data data;
};
struct sentry_resp {
    uint64_t id;
    int64_t val;
    int32_t error;
    uint32_t flags;
};
struct sentry_addfd {
    uint64_t id;
    uint32_t flags;
    uint32_t srcfd;
    uint32_t newfd;
    uint32_t newfd_flags;
};

static char g_root[PATH_MAX];
static int g_trace;
static unsigned long g_stat[8]; /* 命中/改写/代答/失败 */

static const char *kPrefixes[] = {
    "/system", "/system_ext", "/vendor", "/product", "/odm",
    "/data", "/apex", "/linkerconfig", "/sdcard", "/storage",
    "/dev/__properties__", "/dev/graphics", "/dev/andbox", "/proc/self/fd",
    NULL
};

static int map_path(const char *in, char *out, size_t cap)
{
    if (!in || in[0] != '/') return 0;
    size_t rl = strlen(g_root);
    if (rl && strncmp(in, g_root, rl) == 0 &&
        (in[rl] == '/' || in[rl] == '\0')) return 0; /* 已是宿主绝对路径 */
    for (int i = 0; kPrefixes[i]; i++) {
        size_t n = strlen(kPrefixes[i]);
        if (strncmp(in, kPrefixes[i], n) == 0 &&
            (in[n] == '/' || in[n] == '\0')) {
            snprintf(out, cap, "%s%s", g_root, in);
            return 1;
        }
    }
    return 0;
}

/* 本机若没有 process_vm_readv（部分沙箱/老内核），退回 /proc/<pid>/mem。 */
static int mem_rw(pid_t pid, uint64_t addr, void *buf, size_t len, int write)
{
    struct iovec l = { buf, len };
    struct iovec r = { (void *)(uintptr_t)addr, len };
    ssize_t n = write ? process_vm_writev(pid, &l, 1, &r, 1, 0)
                      : process_vm_readv(pid, &l, 1, &r, 1, 0);
    if (n == (ssize_t)len) return 0;
    char path[64];
    snprintf(path, sizeof path, "/proc/%d/mem", (int)pid);
    int fd = open(path, write ? O_RDWR : O_RDONLY);
    if (fd < 0) return -1;
    ssize_t m = write ? pwrite(fd, buf, len, (off_t)addr) : pread(fd, buf, len, (off_t)addr);
    int e = errno;
    close(fd);
    if (m != (ssize_t)len) {
        if (g_trace) dprintf(2, "[sentry] mem_rw(pid=%d, addr=%llx, len=%zu) pread=%zd errno=%d\n",
                             (int)pid, (unsigned long long)addr, len, m, e);
        errno = e; return -1;
    }
    return 0;
}

static int read_remote(pid_t pid, uint64_t addr, void *buf, size_t len)
{
    return mem_rw(pid, addr, buf, len, 0);
}

static int read_str(pid_t pid, uint64_t addr, char *buf, size_t cap)
{
    memset(buf, 0, cap);
    if (read_remote(pid, addr, buf, cap - 1) != 0) {
        /* 跨页字符串：按页小步读，够用即可 */
        size_t got = 0;
        while (got + 1 < cap) {
            size_t chunk = 64;
            if (got + chunk + 1 > cap) chunk = cap - 1 - got;
            if (read_remote(pid, addr + got, buf + got, chunk) != 0) break;
            if (memchr(buf + got, 0, chunk)) return 0;
            got += chunk;
        }
        return buf[0] ? 0 : -1;
    }
    return 0;
}

static int write_remote(pid_t pid, uint64_t addr, const void *buf, size_t len)
{
    return mem_rw(pid, addr, (void *)buf, len, 1);
}

static void reply(int fd, uint64_t id, int64_t val, int32_t err)
{
    struct sentry_resp r;
    memset(&r, 0, sizeof r);
    r.id = id;
    r.val = val;
    r.error = err;
    if (ioctl(fd, SECCOMP_IOCTL_NOTIF_SEND, &r) != 0) g_stat[4]++;
}

#if defined(__x86_64__)
enum {
    S_OPENAT = 257, S_OPENAT2 = 437, S_NEWFSTATAT = 262, S_STATX = 332,
    S_FACCESSAT = 269, S_FACCESSAT2 = 439, S_READLINKAT = 267,
    S_READLINK = 89, S_STAT = 4, S_LSTAT = 6, S_ACCESS = 21
};
#elif defined(__aarch64__)
enum {
    S_OPENAT = 56, S_OPENAT2 = 437, S_NEWFSTATAT = 79, S_STATX = 291,
    S_FACCESSAT = 48, S_FACCESSAT2 = 439, S_READLINKAT = 78,
    S_READLINK = 0, S_STAT = 0, S_LSTAT = 0, S_ACCESS = 0
};
#else
#error "sentry 只实现 x86_64 与 aarch64"
#endif

static int is_watched(uint32_t nr)
{
    return nr == S_OPENAT || nr == S_OPENAT2 || nr == S_NEWFSTATAT ||
           nr == S_STATX || nr == S_FACCESSAT || nr == S_FACCESSAT2 ||
           nr == S_READLINKAT ||
           (S_READLINK > 0 && (nr == S_READLINK || nr == S_STAT ||
                               nr == S_LSTAT || nr == S_ACCESS));
}

static int path_arg_index(uint32_t nr)
{
    if (nr == S_OPENAT || nr == S_OPENAT2 || nr == S_NEWFSTATAT ||
        nr == S_STATX || nr == S_FACCESSAT || nr == S_FACCESSAT2 ||
        nr == S_READLINKAT) return 1;
    return 0; /* readlink / stat / lstat / access */
}

static int install_filter(void)
{
    struct sock_filter ins[64];
    int n = 0;
    uint32_t nrs[12];
    int nr_count = 0;
    nrs[nr_count++] = S_OPENAT;
    nrs[nr_count++] = S_OPENAT2;
    nrs[nr_count++] = S_NEWFSTATAT;
    nrs[nr_count++] = S_STATX;
    nrs[nr_count++] = S_FACCESSAT;
    nrs[nr_count++] = S_FACCESSAT2;
    nrs[nr_count++] = S_READLINKAT;
    if (S_READLINK > 0) {
        nrs[nr_count++] = S_READLINK;
        nrs[nr_count++] = S_STAT;
        nrs[nr_count++] = S_LSTAT;
        nrs[nr_count++] = S_ACCESS;
    }
    ins[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
        (uint32_t)offsetof(struct seccomp_data, arch));
    ins[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
        AUDIT_ARCH_CURRENT, 1, 0);
    ins[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    ins[n++] = (struct sock_filter)BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
        (uint32_t)offsetof(struct seccomp_data, nr));
    for (int i = 0; i < nr_count; i++) {
        ins[n++] = (struct sock_filter)BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K,
            nrs[i], (uint8_t)(nr_count - i), 0);
    }
    ins[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    ins[n++] = (struct sock_filter)BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF);

    struct sock_fprog prog = { .len = (unsigned short)n, .filter = ins };
    return (int)syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER,
                        SECCOMP_FILTER_FLAG_NEW_LISTENER, &prog);
}

/* 返回 1 表示这次通知已处理完，0 表示未处理（需要 CONTINUE）。 */
static int handle(int fd, struct sentry_notif *n)
{
    uint32_t nr = n->data.nr;
    if (!is_watched(nr)) { reply(fd, n->id, 0, 0); return 1; }
    g_stat[0]++;
    int ai = path_arg_index(nr);
    char in[PATH_MAX], out[PATH_MAX];
    if (read_str((pid_t)n->pid, n->data.args[ai], in, sizeof in) != 0 || in[0] != '/') {
        if (g_trace) dprintf(2, "[sentry] 跳过 nr=%u pid=%u ptr=%llx in[0]=%02x '%.32s' args=%llx,%llx,%llx\n", nr, n->pid, (unsigned long long)n->data.args[ai], (unsigned char)in[0], in, (unsigned long long)n->data.args[0], (unsigned long long)n->data.args[1], (unsigned long long)n->data.args[2]);
        struct sentry_resp r;
        memset(&r, 0, sizeof r);
        r.id = n->id;
        r.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        if (ioctl(fd, SECCOMP_IOCTL_NOTIF_SEND, &r) != 0) g_stat[4]++;
        return 1;
    }
    int rewritten = map_path(in, out, sizeof out);
    if (g_trace) dprintf(2, "[sentry] pid=%u nr=%u 路径 %s%s\n", n->pid, nr, in, rewritten ? " (改写)" : "");
    if (!rewritten) {
        struct sentry_resp r;
        memset(&r, 0, sizeof r);
        r.id = n->id;
        r.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        if (ioctl(fd, SECCOMP_IOCTL_NOTIF_SEND, &r) != 0) g_stat[4]++;
        return 1;
    }
    g_stat[1]++;
    if (g_trace) {
        dprintf(2, "[sentry] pid=%u nr=%u %s -> %s\n", n->pid, nr, in, out);
    }

    switch (nr) {
    case S_OPENAT: {
        int flags = (int)n->data.args[2];
        int mode = (int)n->data.args[3];
        int clo = (flags & O_CLOEXEC) != 0;
        int hostfd = open(out, flags & ~O_CLOEXEC, (mode_t)mode);
        if (hostfd < 0) { reply(fd, n->id, 0, -errno); g_stat[3]++; break; }
        struct sentry_addfd a;
        memset(&a, 0, sizeof a);
        a.id = n->id;
        a.flags = SECCOMP_ADDFD_FLAG_SEND;
        a.srcfd = (uint32_t)hostfd;
        a.newfd = 0;
        a.newfd_flags = clo ? (uint32_t)O_CLOEXEC : 0;
        if (ioctl(fd, SECCOMP_IOCTL_NOTIF_ADDFD, &a) != 0) g_stat[4]++;
        close(hostfd);
        g_stat[2]++;
        break;
    }
    case S_OPENAT2:
        /* 结构调整阿太复杂，直接告诉调用方不支持，让它退回 openat */
        reply(fd, n->id, 0, -ENOSYS);
        g_stat[3]++;
        break;
    case S_NEWFSTATAT: {
        struct stat st;
        memset(&st, 0, sizeof st);
        long r = syscall(SYS_newfstatat, AT_FDCWD, out, &st, (int)n->data.args[3]);
        if (r == 0) {
            if (write_remote((pid_t)n->pid, n->data.args[2], &st, sizeof st) != 0) {
                reply(fd, n->id, 0, -EFAULT); g_stat[3]++; break;
            }
            reply(fd, n->id, 0, 0); g_stat[2]++;
        } else { reply(fd, n->id, 0, -errno); g_stat[3]++; }
        break;
    }
    case S_STATX: {
        struct statx sx;
        memset(&sx, 0, sizeof sx);
        long r = syscall(SYS_statx, AT_FDCWD, out, (int)n->data.args[2],
                         (unsigned int)n->data.args[3], &sx);
        if (r == 0) {
            if (write_remote((pid_t)n->pid, n->data.args[4], &sx, sizeof sx) != 0) {
                reply(fd, n->id, 0, -EFAULT); g_stat[3]++; break;
            }
            reply(fd, n->id, 0, 0); g_stat[2]++;
        } else { reply(fd, n->id, 0, -errno); g_stat[3]++; }
        break;
    }
    case S_FACCESSAT:
    case S_FACCESSAT2: {
        int flags = (nr == S_FACCESSAT2) ? (int)n->data.args[3] : 0;
        long r = syscall(SYS_faccessat2, AT_FDCWD, out, (int)n->data.args[2], flags);
        if (r != 0 && errno == ENOSYS) {
            r = syscall(SYS_faccessat, AT_FDCWD, out, (int)n->data.args[2]);
        }
        if (r == 0) { reply(fd, n->id, 0, 0); g_stat[2]++; }
        else { reply(fd, n->id, 0, -errno); g_stat[3]++; }
        break;
    }
#if defined(__x86_64__)
    case S_READLINK: {
        char tmp[PATH_MAX];
        long r = syscall(SYS_readlinkat, AT_FDCWD, out, tmp, sizeof tmp - 1);
        if (r < 0) { reply(fd, n->id, 0, -errno); g_stat[3]++; break; }
        size_t bufsiz = (size_t)n->data.args[2];
        if ((size_t)r < bufsiz) bufsiz = (size_t)r;
        if (bufsiz && write_remote((pid_t)n->pid, n->data.args[1], tmp, bufsiz) != 0) {
            reply(fd, n->id, 0, -EFAULT); g_stat[3]++; break;
        }
        reply(fd, n->id, (int64_t)r, 0); g_stat[2]++;
        break;
    }
    case S_ACCESS: {
        long r = syscall(SYS_faccessat, AT_FDCWD, out, (int)n->data.args[1]);
        if (r == 0) { reply(fd, n->id, 0, 0); g_stat[2]++; }
        else { reply(fd, n->id, 0, -errno); g_stat[3]++; }
        break;
    }
    case S_STAT:
    case S_LSTAT: {
        struct stat st;
        memset(&st, 0, sizeof st);
        long r = syscall(SYS_newfstatat, AT_FDCWD, out, &st,
                         (nr == S_LSTAT) ? AT_SYMLINK_NOFOLLOW : 0);
        if (r == 0) {
            if (write_remote((pid_t)n->pid, n->data.args[1], &st, sizeof st) != 0) {
                reply(fd, n->id, 0, -EFAULT); g_stat[3]++; break;
            }
            reply(fd, n->id, 0, 0); g_stat[2]++;
        } else { reply(fd, n->id, 0, -errno); g_stat[3]++; }
        break;
    }
#endif
    case S_READLINKAT: {
        char tmp[PATH_MAX];
        long r = syscall(SYS_readlinkat, AT_FDCWD, out, tmp, sizeof tmp - 1);
        if (r < 0) { reply(fd, n->id, 0, -errno); g_stat[3]++; break; }
        size_t bufsiz = (size_t)n->data.args[3];
        uint64_t bufaddr = n->data.args[2];
        if ((size_t)r < bufsiz) bufsiz = (size_t)r;
        if (bufsiz && write_remote((pid_t)n->pid, bufaddr, tmp, bufsiz) != 0) {
            reply(fd, n->id, 0, -EFAULT); g_stat[3]++; break;
        }
        reply(fd, n->id, (int64_t)r, 0); g_stat[2]++;
        break;
    }
    default:
        reply(fd, n->id, 0, -ENOSYS);
        g_stat[3]++;
        break;
    }
    return 1;
}

static void usage(const char *p)
{
    fprintf(stderr, "用法: %s --root <盒子根> [--stats] [--trace] -- <程序> [参数...]\n", p);
}

int main(int argc, char **argv)
{
    const char *root = getenv("SENTRY_ROOT");
    int stats = 0;
    int i = 1;
    for (; i < argc; i++) {
        if (strcmp(argv[i], "--root") == 0 && i + 1 < argc) root = argv[++i];
        else if (strcmp(argv[i], "--stats") == 0) stats = 1;
        else if (strcmp(argv[i], "--trace") == 0) g_trace = 1;
        else if (strcmp(argv[i], "--") == 0) { i++; break; }
        else break;
    }
    if (!root || i >= argc) { usage(argv[0]); return 2; }
    if (getenv("SENTRY_TRACE")) g_trace = 1;
    if (!realpath(root, g_root)) {
        if (root[0] != '/') { perror("realpath root"); return 2; }
        snprintf(g_root, sizeof g_root, "%s", root);
    }

    /* 入口程序本身也要进盒子：/system/bin/foo → <root>/system/bin/foo */
    char prog[PATH_MAX];
    if (map_path(argv[i], prog, sizeof prog)) {
        if (g_trace) dprintf(2, "[sentry] 入口 %s -> %s\n", argv[i], prog);
        argv[i] = prog;
    }

    int sv[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) != 0) {
        perror("socketpair"); return 1;
    }
    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }
    if (pid == 0) {
        close(sv[0]);
        if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) { perror("no_new_privs"); _exit(126); }
        int lfd = install_filter();
        if (lfd < 0) {
            /* 老内核不认 NEW_LISTENER：退化为直接跑，不拦截 */
            dprintf(2, "[sentry] seccomp 不可用（%s），直接运行\n", strerror(errno));
            execvp(argv[i], &argv[i]);
            _exit(127);
        }
        char c = 'L';
        struct iovec io = { &c, 1 };
        char cbuf[CMSG_SPACE(sizeof(int))];
        memset(cbuf, 0, sizeof cbuf);
        struct msghdr mh;
        memset(&mh, 0, sizeof mh);
        mh.msg_iov = &io; mh.msg_iovlen = 1;
        mh.msg_control = cbuf; mh.msg_controllen = sizeof cbuf;
        struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
        cm->cmsg_level = SOL_SOCKET; cm->cmsg_type = SCM_RIGHTS;
        cm->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cm), &lfd, sizeof(int));
        sendmsg(sv[1], &mh, 0);
        close(lfd);
        execvp(argv[i], &argv[i]);
        dprintf(2, "[sentry] exec %s 失败: %s\n", argv[i], strerror(errno));
        _exit(127);
    }

    close(sv[1]);
    int lfd = -1;
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr mh;
    struct iovec io;
    char c;
    memset(&mh, 0, sizeof mh);
    memset(cbuf, 0, sizeof cbuf);
    io.iov_base = &c; io.iov_len = 1;
    mh.msg_iov = &io; mh.msg_iovlen = 1;
    mh.msg_control = cbuf; mh.msg_controllen = sizeof cbuf;
    ssize_t rn = recvmsg(sv[0], &mh, 0);
    if (rn > 0) {
        struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
        if (cm && cm->cmsg_type == SCM_RIGHTS) memcpy(&lfd, CMSG_DATA(cm), sizeof(int));
    }
    close(sv[0]);

    int status = 0;
    if (lfd < 0) {
        waitpid(pid, &status, 0);
    } else {
        for (;;) {
            struct pollfd pfd = { lfd, POLLIN, 0 };
            int pr = poll(&pfd, 1, 200);
            if (pr > 0 && (pfd.revents & POLLIN)) {
                struct sentry_notif n;
                memset(&n, 0, sizeof n);
                if (ioctl(lfd, SECCOMP_IOCTL_NOTIF_RECV, &n) == 0) {
                    handle(lfd, &n);
                    continue;
                }
            }
            if (pr == 0 || (pr > 0 && (pfd.revents & POLLHUP))) {
                /* 子进程可能已经退了：回收后再确认一次没有新通知 */
                pid_t w = waitpid(pid, &status, WNOHANG);
                if (w == pid) break;
                if (pr > 0 && (pfd.revents & POLLHUP)) break;
            }
            if (pr < 0 && errno != EINTR) break;
        }
        waitpid(pid, &status, 0);
        close(lfd);
    }
    int code = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
    if (stats) {
        dprintf(2, "[sentry] 通知=%lu 改写=%lu 代答=%lu 失败=%lu 发送错=%lu rc=%d\n",
                g_stat[0], g_stat[1], g_stat[2], g_stat[3], g_stat[4], code);
    }
    return code;
}