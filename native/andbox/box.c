/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * andbox —— 宿主内核上直接跑 guest 用户空间的路径沙盒。
 *
 * 思路和 AndVM 那套一致：不做 CPU 模拟、不起固件，靠 ptrace 在系统调用入口
 * 把 guest 的 /system、/vendor、/data… 改写成宿主机上的 <root>/system 等，
 * 再让内核照常执行 guest 的 ELF。普通应用没有 mount namespace 权限，
 * 这是无 root 条件下唯一能"挂上就跑"的路子（proot 同类做法，这里是自研精简版）。
 *
 * 当前覆盖：execve / openat / faccessat / readlinkat / fstatat / statx。
 * 路径改写把新字符串写到被跟踪进程的栈上，然后改寄存器里的指针。
 */
#define _GNU_SOURCE
#include <sys/ptrace.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <sys/uio.h>
#include <sys/stat.h>
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>
#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <errno.h>
#include <stdint.h>
#include <limits.h>
#include <elf.h>
#include <sys/stat.h>

#if defined(__x86_64__)
#include <sys/user.h>
typedef struct user_regs_struct regs_t;
#elif defined(__aarch64__)
#include <asm/ptrace.h>
#include <sys/uio.h>
#include <elf.h>
typedef struct user_pt_regs regs_t;
#else
#error "andbox 只实现 x86_64 与 aarch64"
#endif

/* 内核 struct ptrace_syscall_info 的等价定义：glibc 头里没有，自己写一份。 */
struct andbox_syscall_info {
    uint8_t op;
    uint8_t pad[3];
    uint32_t arch;
    uint64_t ip;
    uint64_t sp;
    union {
        struct { uint64_t nr; uint64_t args[6]; } entry;
        struct { int64_t rval; uint8_t is_error; } exit;
        struct { uint64_t nr; uint64_t args[6]; uint32_t ret_data; } seccomp;
    };
};

static char g_root[PATH_MAX];

/* guest 里这些顶层目录要落到盒子根下；其余路径原样透传。 */
static const char *kPrefixes[] = {
    "/system", "/system_ext", "/vendor", "/product", "/odm",
    "/data", "/apex", "/linkerconfig", "/sdcard", "/storage",
    "/dev/__properties__", "/dev/graphics", "/dev/andbox", "/proc/self/fd",
    NULL
};

static int map_path(const char *in, char *out, size_t cap)
{
    if (!in || in[0] != '/') return 0;
    for (int i = 0; kPrefixes[i]; i++) {
        size_t n = strlen(kPrefixes[i]);
        if (strncmp(in, kPrefixes[i], n) != 0) continue;
        /* "/systemx" 不算命中 "/system" */
        if (in[n] != '\0' && in[n] != '/') continue;
        int w = snprintf(out, cap, "%s%s", g_root, in);
        return w > 0 && (size_t)w < cap;
    }
    return 0;
}

/* 逐字读到 NUL：process_vm_readv 一次要 4 KB 会跨页失败，实测就是这一步把改写漏掉。 */
static int read_str(pid_t pid, uint64_t addr, char *buf, size_t cap)
{
    for (size_t i = 0; i + 8 <= cap; i += 8) {
        errno = 0;
        long w = ptrace(PTRACE_PEEKDATA, pid, (void *)(uintptr_t)(addr + i), NULL);
        if (errno) return -1;
        memcpy(buf + i, &w, 8);
        if (memchr(&w, 0, 8)) return 0;
    }
    buf[cap - 1] = '\0';
    return -1;
}

static int read_mem(pid_t pid, uint64_t addr, void *buf, size_t len)
{
    struct iovec local = { buf, len }, remote = { (void *)(uintptr_t)addr, len };
    ssize_t n = process_vm_readv(pid, &local, 1, &remote, 1, 0);
    return n == (ssize_t)len ? 0 : -1;
}

/* process_vm_writev 在这个环境里直接 ENOSYS，退回 PTRACE_POKEDATA 逐字写。 */
static int write_str(pid_t pid, uint64_t addr, const char *s, size_t len)
{
    for (size_t i = 0; i < len; i += 8) {
        long w = 0;
        size_t n = len - i >= 8 ? 8 : len - i;
        if (n < 8) {
            errno = 0;
            w = ptrace(PTRACE_PEEKDATA, pid, (void *)(uintptr_t)(addr + i), NULL);
            if (errno) return -1;
        }
        memcpy(&w, s + i, n);
        if (ptrace(PTRACE_POKEDATA, pid, (void *)(uintptr_t)(addr + i), (void *)w) != 0) return -1;
    }
    return 0;
}

static int write_mem(pid_t pid, uint64_t addr, const void *buf, size_t len)
{
    struct iovec local = { (void *)buf, len }, remote = { (void *)(uintptr_t)addr, len };
    ssize_t n = process_vm_writev(pid, &local, 1, &remote, 1, 0);
    return n == (ssize_t)len ? 0 : -1;
}

#if defined(__x86_64__)
static uint64_t *arg_slot(regs_t *r, int idx)
{
    switch (idx) {
    case 0: return (uint64_t *)&r->rdi;
    case 1: return (uint64_t *)&r->rsi;
    case 2: return (uint64_t *)&r->rdx;
    case 3: return (uint64_t *)&r->r10;
    default: return NULL;
    }
}
static int sys_no(regs_t *r) { return (int)r->orig_rax; }
#else
static uint64_t *arg_slot(regs_t *r, int idx)
{
    return (idx >= 0 && idx < 6) ? (uint64_t *)&r->regs[idx] : NULL;
}
static int sys_no(regs_t *r) { return (int)r->regs[8]; }
#endif

static int get_regs(pid_t pid, regs_t *r)
{
#if defined(__x86_64__)
    return ptrace(PTRACE_GETREGS, pid, NULL, r);
#else
    struct iovec io = { r, sizeof(*r) };
    return ptrace(PTRACE_GETREGSET, pid, (void *)NT_PRSTATUS, &io);
#endif
}

static int set_regs(pid_t pid, regs_t *r)
{
#if defined(__x86_64__)
    return ptrace(PTRACE_SETREGS, pid, NULL, r);
#else
    struct iovec io = { r, sizeof(*r) };
    return ptrace(PTRACE_SETREGSET, pid, (void *)NT_PRSTATUS, &io);
#endif
}

/* syscall 参数里第 idx 个是路径时，把它改写成盒子内的路径。 */
static void patch_arg(pid_t pid, regs_t *r, int idx)
{
    uint64_t *slot = arg_slot(r, idx);
    if (!slot || !*slot) return;
    char guest[PATH_MAX];
    if (read_str(pid, *slot, guest, sizeof(guest) - 1) != 0) return;
    guest[sizeof(guest) - 1] = '\0';
    if (guest[0] != '/') return;

    char mapped[PATH_MAX];
    if (!map_path(guest, mapped, sizeof(mapped))) return;
    if (getenv("ANDBOX_TRACE")) fprintf(stderr, "[andbox] %s -> %s\n", guest, mapped);

    /* 新字符串写到子进程栈下方，再把参数指针指过去。 */
    uint64_t sp;
#if defined(__x86_64__)
    sp = r->rsp;
#else
    sp = r->sp;
#endif
    uint64_t dst = (sp - 2048) & ~0xfULL;
    size_t len = strlen(mapped) + 1;
    if (write_str(pid, dst, mapped, len) != 0) {
        if (getenv("ANDBOX_TRACE")) fprintf(stderr, "[andbox] 写栈失败 dst=%llx: %s\n", (unsigned long long)dst, strerror(errno));
        return;
    }
    *slot = dst;
    set_regs(pid, r);
}

static void handle_syscall(pid_t pid, regs_t *r)
{
    int nr = sys_no(r);
#if defined(__x86_64__)
    switch (nr) {
    case 59:  patch_arg(pid, r, 0); break;            /* execve */
    case 257: patch_arg(pid, r, 1); break;            /* openat */
    case 2:   patch_arg(pid, r, 0); break;            /* open */
    case 4:   patch_arg(pid, r, 0); break;            /* stat */
    case 21:  patch_arg(pid, r, 0); break;            /* access */
    case 89:  patch_arg(pid, r, 0); break;            /* readlink */
    case 262: patch_arg(pid, r, 1); break;            /* newfstatat */
    case 267: patch_arg(pid, r, 1); break;            /* readlinkat */
    case 332: patch_arg(pid, r, 1); break;            /* statx */
    default: break;
    }
#else
    switch (nr) {
    case 221: patch_arg(pid, r, 0); break;            /* execve */
    case 56:  patch_arg(pid, r, 1); break;            /* openat */
    case 48:  patch_arg(pid, r, 1); break;            /* faccessat */
    case 78:  patch_arg(pid, r, 1); break;            /* readlinkat */
    case 79:  patch_arg(pid, r, 1); break;            /* fstatat */
    case 291: patch_arg(pid, r, 1); break;            /* statx */
    default: break;
    }
#endif
}

/* 动态链接的 guest 程序，PT_INTERP 写的是 /system/bin/linker64（宿主没有这个路径）。
 * 这里读出 interp，若盒子内存在，就直接用盒子里的 linker 启动 guest 程序。 */
static int elf_interp(const char *path, char *out, size_t cap)
{
    int fd = open(path, O_RDONLY);
    if (fd < 0) return 0;
    Elf64_Ehdr eh;
    if (read(fd, &eh, sizeof eh) != (ssize_t)sizeof eh || memcmp(eh.e_ident, ELFMAG, 4) != 0) {
        close(fd);
        return 0;
    }
    for (int i = 0; i < eh.e_phnum; i++) {
        Elf64_Phdr ph;
        if (pread(fd, &ph, sizeof ph, (off_t)eh.e_phoff + (off_t)i * eh.e_phentsize) != (ssize_t)sizeof ph)
            break;
        if (ph.p_type != PT_INTERP) continue;
        if (ph.p_filesz == 0 || ph.p_filesz >= cap) break;
        if (pread(fd, out, ph.p_filesz, (off_t)ph.p_offset) != (ssize_t)ph.p_filesz) break;
        out[ph.p_filesz - 1] = '\0';
        close(fd);
        return 1;
    }
    close(fd);
    return 0;
}

#ifndef __WALL
#define __WALL 0x40000000
#endif

#define MAX_TIDS 512
static pid_t g_tids[MAX_TIDS];
static int g_ntid;

static void add_tid(pid_t t)
{
    for (int i = 0; i < g_ntid; i++) if (g_tids[i] == t) return;
    if (g_ntid < MAX_TIDS) g_tids[g_ntid++] = t;
}

static void drop_tid(pid_t t)
{
    for (int i = 0; i < g_ntid; i++) {
        if (g_tids[i] != t) continue;
        g_tids[i] = g_tids[--g_ntid];
        return;
    }
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "用法: %s <盒子根目录> <程序> [参数…]\n", argv[0]);
        return 2;
    }
    if (realpath(argv[1], g_root) == NULL) {
        fprintf(stderr, "andbox: 盒子根目录无效: %s\n", argv[1]);
        return 2;
    }

    /* 决定实际要 exec 的宿主路径：动态程序交给盒子里的 linker 拉起。 */
    char hostExe[PATH_MAX];
    char interp[PATH_MAX];
    char *childArgv[64];
    const char *execPath = argv[2];
    int childArgc = 0;
    childArgv[childArgc++] = argv[2];
    for (int i = 3; i < argc && childArgc < 62; i++) childArgv[childArgc++] = argv[i];
    childArgv[childArgc] = NULL;

    if (map_path(argv[2], hostExe, sizeof hostExe) && elf_interp(hostExe, interp, sizeof interp)) {
        char mappedInterp[PATH_MAX];
        if (map_path(interp, mappedInterp, sizeof mappedInterp) &&
            access(mappedInterp, X_OK) == 0) {
            char *alt[64];
            int n = 0;
            alt[n++] = mappedInterp;
            alt[n++] = argv[2];
            for (int i = 3; i < argc && n < 62; i++) alt[n++] = argv[i];
            alt[n] = NULL;
            for (int i = 0; i <= n; i++) childArgv[i] = alt[i];
            execPath = mappedInterp;
            if (getenv("ANDBOX_TRACE"))
                fprintf(stderr, "[andbox] 动态程序经 %s 启动 %s\n", mappedInterp, argv[2]);
        }
    }

    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }
    if (pid == 0) {
        /* guest 的库都在盒子里，ld 必须按盒子找，不能回落到宿主 /system/lib64。 */
        char libs[PATH_MAX * 3];
        snprintf(libs, sizeof libs, "%s/system/lib64:%s/system/lib:%s/system_ext/lib64:%s/vendor/lib64",
                 g_root, g_root, g_root, g_root);
        setenv("LD_LIBRARY_PATH", libs, 1);
        ptrace(PTRACE_TRACEME, 0, NULL, NULL);
        raise(SIGSTOP);
        execv(execPath, childArgv);
        perror("execv");
        _exit(127);
    }

    int status;
    if (waitpid(pid, &status, 0) < 0) return 1;
    if (ptrace(PTRACE_SETOPTIONS, pid, NULL,
               (void *)(long)(PTRACE_O_TRACESYSGOOD | PTRACE_O_EXITKILL |
                              PTRACE_O_TRACECLONE | PTRACE_O_TRACEFORK |
                              PTRACE_O_TRACEVFORK | PTRACE_O_TRACEEXEC)) != 0) {
        perror("andbox: PTRACE_SETOPTIONS");
        return 1;
    }
    add_tid(pid);
    ptrace(PTRACE_SYSCALL, pid, NULL, NULL);

    for (;;) {
        pid_t t = waitpid(-1, &status, __WALL);
        if (t < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (WIFEXITED(status) || WIFSIGNALED(status)) {
            drop_tid(t);
            if (g_ntid == 0) {
                if (WIFEXITED(status)) return WEXITSTATUS(status);
                return 128 + WTERMSIG(status);
            }
            continue;
        }
        if (!WIFSTOPPED(status)) continue;

        int sig = WSTOPSIG(status);
        unsigned event = (unsigned)status >> 16;

        /* 新线程/子进程：内核先把创建者停住，新 tid 也在等我们接手。 */
        if (sig == SIGTRAP && event) {
            if (event == PTRACE_EVENT_CLONE || event == PTRACE_EVENT_FORK ||
                event == PTRACE_EVENT_VFORK) {
                unsigned long ntid = 0;
                if (ptrace(PTRACE_GETEVENTMSG, t, NULL, &ntid) == 0 && ntid)
                    add_tid((pid_t)ntid);
            }
            ptrace(PTRACE_SYSCALL, t, NULL, NULL);
            continue;
        }

        if (sig == (SIGTRAP | 0x80)) {
            struct andbox_syscall_info si;
            memset(&si, 0, sizeof si);
            long got = ptrace(PTRACE_GET_SYSCALL_INFO, t, (void *)sizeof si, &si);
            regs_t r;
            if (got >= 56 && si.op == 1 && get_regs(t, &r) == 0) {
                if (getenv("ANDBOX_TRACE")) fprintf(stderr, "[andbox] pid=%d syscall %lld\n", (int)t, (long long)si.entry.nr);
                handle_syscall(t, &r);
            }
            ptrace(PTRACE_SYSCALL, t, NULL, NULL);
            continue;
        }

        /* execve 成功后的 SIGTRAP 不能转发，否则新进程当场被打死。 */
        if (sig == SIGTRAP) {
            ptrace(PTRACE_SYSCALL, t, NULL, NULL);
            continue;
        }
        ptrace(PTRACE_SYSCALL, t, NULL, (void *)(long)sig);
    }
    return 1;
}
