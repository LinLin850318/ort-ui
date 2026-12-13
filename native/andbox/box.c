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
    "/dev/__properties__", "/dev/andbox", "/proc/self/fd",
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

    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }
    if (pid == 0) {
        ptrace(PTRACE_TRACEME, 0, NULL, NULL);
        raise(SIGSTOP);
        execvp(argv[2], &argv[2]);
        perror("execvp");
        _exit(127);
    }

    int status;
    waitpid(pid, &status, 0);
    if (ptrace(PTRACE_SETOPTIONS, pid, NULL,
               (void *)(PTRACE_O_TRACESYSGOOD | PTRACE_O_EXITKILL)) != 0) {
        perror("andbox: PTRACE_SETOPTIONS");
        return 1;
    }

    int in_call = 1; (void)in_call;
    for (;;) {
        ptrace(PTRACE_SYSCALL, pid, NULL, NULL);
        if (waitpid(pid, &status, 0) < 0) break;
        if (WIFEXITED(status)) return WEXITSTATUS(status);
        if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
        if (!WIFSTOPPED(status)) continue;

        int sig = WSTOPSIG(status);
        if (getenv("ANDBOX_TRACE")) fprintf(stderr, "[andbox] stop sig=%d\n", sig);
        if (sig == (SIGTRAP | 0x80)) {
            /* 用内核给的结构判断 entry，比靠翻转计数可靠（信号中断会打乱计数）。 */
            struct andbox_syscall_info si;
            memset(&si, 0, sizeof si);
            long got = ptrace(PTRACE_GET_SYSCALL_INFO, pid, (void *)sizeof si, &si);
            regs_t r;
            if (getenv("ANDBOX_TRACE")) fprintf(stderr, "[andbox] info got=%ld op=%d nr=%lld\n", got, (int)si.op, (long long)si.entry.nr);
            if (got >= 56 && si.op == 1) {
                if (get_regs(pid, &r) == 0) {
                    if (getenv("ANDBOX_TRACE")) fprintf(stderr, "[andbox] syscall %lld\n", (long long)si.entry.nr);
                    handle_syscall(pid, &r);
                }
            }
            in_call = 0;
            continue;
        }
        /* execve 成功后内核给一个 SIGTRAP；转发给 guest 会把新进程直接打死。 */
        if (sig == SIGTRAP) continue;
        /* 其余信号原样转交，避免 guest 卡死在 SIGSTOP/SIGCHLD 上。 */
        ptrace(PTRACE_SYSCALL, pid, NULL, (void *)(long)sig);
        if (waitpid(pid, &status, 0) < 0) break;
        if (WIFEXITED(status)) return WEXITSTATUS(status);
    }
    return 1;
}