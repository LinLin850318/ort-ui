/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * nexec —— 无 root 的「假根」启动器
 *
 * 原理：ptrace 跟踪客机进程，在所有带路径的系统调用进入内核前，
 * 把 /system、/vendor、/apex… 这类绝对路径重写成 <box_root>/system…，
 * 于是未修改的客机二进制会以为自己跑在真实的根文件系统上。
 *
 * 这就是 AndVM 那套「宿主内核直接跑客机用户空间 + 自研 init」的核心机制，
 * 不用 chroot（普通应用没有 mount 权限），也不用 QEMU。
 *
 * 用法：
 *   nexec --root /data/user/0/com.ortui.vm/files/moyun/root /system/bin/mocomp --root ...
 * 环境：
 *   NEXEC_ROOT   等价于 --root
 *   NEXEC_DEBUG=1 打印每次重写
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <sys/ptrace.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <sys/uio.h>
#include <sys/user.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <elf.h>
#if defined(__aarch64__)
#  include <asm/ptrace.h>
#  ifndef NT_PRSTATUS
#    define NT_PRSTATUS 1
#  endif
#endif
#include <limits.h>

/* 进入/退出判定优先用 PTRACE_GET_SYSCALL_INFO（内核 5.3+），失败再退回交替计数 */
#ifndef PTRACE_GET_SYSCALL_INFO
#define PTRACE_GET_SYSCALL_INFO 0x420e
#endif
#ifndef PTRACE_SYSCALL_INFO_ENTRY
#define PTRACE_SYSCALL_INFO_ENTRY 1
#endif
struct nexec_syscall_info {
    unsigned char op;
    unsigned char pad[3];
    unsigned int arch;
    unsigned long long instruction_pointer;
    unsigned long long stack_pointer;
    union {
        struct { unsigned long long nr; unsigned long long args[6]; } entry;
        struct { long long rval; unsigned char is_error; } exit;
        /* 内核里 seccomp 分支带 ret_data，联合体才是 64 字节、结构体才 88 字节；
           少这 8 字节时 PTRACE_GET_SYSCALL_INFO 直接 EINVAL */
        struct { unsigned long long nr; unsigned long long args[6];
                 unsigned int ret_data; unsigned char pad2[4]; } seccomp;
    } u;
};
#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

#if defined(__aarch64__)
#  define REG_NR        regs.regs[8]
#  define REG_ARG(n)    regs.regs[(n)]
#  define SET_NR(r, v)  (r).regs[8] = (uint64_t)(v)
#  define SET_ARG(r, n, v) (r).regs[(n)] = (uint64_t)(v)
#  define GET_ARG(r, n) ((long)(r).regs[(n)])
#  define GET_RET(r)    ((long)(r).regs[0])
#  define SET_RET(r, v) ((r).regs[0] = (uint64_t)(v))
#  define SKIP_SYSCALL(r) ((void)(r))
#  define SP_REG        regs.regs[31]
#  define GET_SP        ((unsigned long)regs.regs[31])
#  define SYS_MMAP      222
#else
#  define REG_NR        regs.orig_rax
#  define REG_ARG(n)    (n == 0 ? regs.rdi : n == 1 ? regs.rsi : n == 2 ? regs.rdx : n == 3 ? regs.r10 : n == 4 ? regs.r8 : regs.r9)
#  define SET_NR(r, v)  (r).orig_rax = (uint64_t)(v)
#  define SET_ARG(r, n, v) do { \
        if ((n) == 0) (r).rdi = (uint64_t)(v); else if ((n) == 1) (r).rsi = (uint64_t)(v); \
        else if ((n) == 2) (r).rdx = (uint64_t)(v); else if ((n) == 3) (r).r10 = (uint64_t)(v); \
        else if ((n) == 4) (r).r8 = (uint64_t)(v); else (r).r9 = (uint64_t)(v); } while (0)
#  define GET_ARG(r, n) ((long)((n) == 0 ? (r).rdi : (n) == 1 ? (r).rsi : (n) == 2 ? (r).rdx : (n) == 3 ? (r).r10 : (n) == 4 ? (r).r8 : (r).r9))
#  define GET_RET(r)    ((long)(r).rax)
#  define SET_RET(r, v) ((r).rax = (uint64_t)(v))
/* x86_64 在 syscall-enter-stop 时 rip 已经指向 syscall 的下一条指令，
   再 +2 会跳进半条指令里（踩过：进程直接 SIGILL） */
#  define SKIP_SYSCALL(r) ((void)(r))
#  define SP_REG        regs.rsp
#  define GET_SP        ((unsigned long)regs.rsp)
#  define SYS_MMAP      9
#endif

#ifdef __x86_64__
#  define SYS_OPENAT      257
#  define SYS_OPENAT2     437
#  define SYS_NEWFSTATAT  262
#  define SYS_STATX       332
#  define SYS_READLINKAT  267
#  define SYS_FACCESSAT   269
#  define SYS_FACCESSAT2  439
#  define SYS_EXECVE      59
#  define SYS_EXECVEAT    322
#  define SYS_CHDIR       80
#  define SYS_STAT        4
#  define SYS_LSTAT       6
#  define SYS_ACCESS      21
#  define SYS_READLINK    89
#  define SYS_UNLINKAT    263
#  define SYS_MKDIRAT     258
#  define SYS_OPEN        2
#else
#  define SYS_OPENAT      56
#  define SYS_OPENAT2     437
#  define SYS_NEWFSTATAT  79
#  define SYS_STATX       291
#  define SYS_READLINKAT  78
#  define SYS_FACCESSAT   48
#  define SYS_FACCESSAT2  439
#  define SYS_EXECVE      221
#  define SYS_EXECVEAT    281
#  define SYS_CHDIR       49
#  define SYS_ACCESS      0xFFFF
#  define SYS_READLINK    0xFFFF
#  define SYS_UNLINKAT    35
#  define SYS_MKDIRAT     34
#  define SYS_OPEN        0xFFFF
#endif

#if defined(__aarch64__)
typedef struct user_pt_regs NRegs;
static int nexec_getregs(pid_t pid, NRegs *r)
{
    struct iovec io = { r, sizeof(*r) };
    return (int)ptrace(PTRACE_GETREGSET, pid, (void *)(long)NT_PRSTATUS, &io);
}
static int nexec_setregs(pid_t pid, NRegs *r)
{
    struct iovec io = { r, sizeof(*r) };
    return (int)ptrace(PTRACE_SETREGSET, pid, (void *)(long)NT_PRSTATUS, &io);
}
#else
typedef struct user_regs_struct NRegs;
static int nexec_getregs(pid_t pid, NRegs *r) { return (int)ptrace(PTRACE_GETREGS, pid, 0, r); }
static int nexec_setregs(pid_t pid, NRegs *r) { return (int)ptrace(PTRACE_SETREGS, pid, 0, r); }
#endif

static char g_root[PATH_MAX];
static int g_debug;
static const char *g_cwd = NULL;
static pid_t g_main_pid = 0;
static int g_follow = 1;      /* 跟随 fork/clone：init 会 fork 出一堆服务 */
static int g_fake = 0;        /* 伪造需要特权的系统调用 */

/*
 * 客机 init 一上来就是 mount tmpfs、mknod 设备、setuid…，普通应用全被拒。
 * 这些调用失败会让 init 直接放弃后续动作，所以这里在入口处"假装成功"：
 * 直接把返回值写成 0 并跳过 syscall 指令，系统调用根本不进内核。
 * 副作用是客机以为自己挂上了，实际没有——对"能不能继续往下走"足够了。
 */
#define FAKE_MAX 64
static struct { pid_t pid; int next_entry; int next_exit; } g_force[FAKE_MAX];
static void force_entry(pid_t pid)
{
    for (int i = 0; i < FAKE_MAX; i++) {
        if (g_force[i].pid == pid || g_force[i].pid == 0) { g_force[i].pid = pid; g_force[i].next_entry = 1; return; }
    }
}
static int take_force(pid_t pid)
{
    for (int i = 0; i < FAKE_MAX; i++)
        if (g_force[i].pid == pid && g_force[i].next_entry) { g_force[i].next_entry = 0; return 1; }
    return 0;
}
static void force_exit(pid_t pid)
{
    for (int i = 0; i < FAKE_MAX; i++) {
        if (g_force[i].pid == pid || g_force[i].pid == 0) { g_force[i].pid = pid; g_force[i].next_exit = 1; return; }
    }
}
static int take_force_exit(pid_t pid)
{
    for (int i = 0; i < FAKE_MAX; i++)
        if (g_force[i].pid == pid && g_force[i].next_exit) { g_force[i].next_exit = 0; return 1; }
    return 0;
}

static int fake_zero_syscall(long nr)
{
    switch (nr) {
    case SYS_mount: case SYS_umount2:
#ifdef SYS_mknod
    case SYS_mknod:
#endif
    case SYS_mknodat:
#ifdef SYS_setuid
    case SYS_setuid:
#endif
    case SYS_setgid: case SYS_setresuid: case SYS_setresgid: case SYS_setgroups:
    case SYS_chroot: case SYS_pivot_root: case SYS_reboot: case SYS_swapon: case SYS_swapoff:
#ifdef SYS_sethostname
    case SYS_sethostname:
#endif
#ifdef SYS_setdomainname
    case SYS_setdomainname:
#endif
    case SYS_settimeofday: case SYS_clock_settime: case SYS_capset:
        return 1;
    default:
        return 0;
    }
}
static void *g_scratch;          /* 被跟踪进程里的暂存页 */
static size_t g_scratch_len = 4096;

/* 需要重写的路径前缀：只重写客机镜像相关的，/dev /proc /sys 不动 */
static const char *kPrefixes[] = {
    "/system", "/system_ext", "/vendor", "/product", "/odm", "/apex",
    "/linkerconfig", "/init.environ.rc", "/data/local/tmp", "/dev", NULL
};

/* process_vm_readv 在个别内核/沙箱里不可用，退回 PTRACE_PEEKDATA 逐字读 */
static int peek_mem(pid_t pid, void *addr, void *buf, size_t len)
{
    size_t off = 0;
    while (off < len) {
        errno = 0;
        long word = ptrace(PTRACE_PEEKDATA, pid, (char *)addr + off, 0);
        if (word == -1 && errno) return -1;
        size_t n = sizeof(long);
        if (n > len - off) n = len - off;
        memcpy((char *)buf + off, &word, n);
        off += n;
    }
    return 0;
}

static int read_mem(pid_t pid, void *addr, void *buf, size_t len)
{
    struct iovec local = { buf, len };
    struct iovec remote = { addr, len };
    ssize_t n = process_vm_readv(pid, &local, 1, &remote, 1, 0);
    if (n == (ssize_t)len) return 0;
    return peek_mem(pid, addr, buf, len);
}

static int write_mem(pid_t pid, void *addr, const void *buf, size_t len)
{
    struct iovec local = { (void *)buf, len };
    struct iovec remote = { addr, len };
    ssize_t n = process_vm_writev(pid, &local, 1, &remote, 1, 0);
    if (n == (ssize_t)len) return 0;
    /* 退路：先读原字再改写，避免覆盖相邻字节 */
    size_t off = 0;
    while (off < len) {
        long word = ptrace(PTRACE_PEEKDATA, pid, (char *)addr + off, 0);
        if (word == -1 && errno) return -1;
        size_t n2 = sizeof(long);
        if (n2 > len - off) n2 = len - off;
        memcpy(&word, (const char *)buf + off, n2);
        if (ptrace(PTRACE_POKEDATA, pid, (char *)addr + off, word) < 0) return -1;
        off += n2;
    }
    return 0;
}

/* 暂存区不再预留：每次重写时取当前 SP 下方 2KB 的空闲栈空间写字符串，
   不动栈指针，也不会覆盖调用者的活动帧（早期版本把 SP 下移后又往 SP 上方写，
   正好写进调用者帧里，客机必崩）。 */
static int reserve_scratch(pid_t pid) { (void)pid; return 0; }

static int should_remap(const char *p)
{
    for (int i = 0; kPrefixes[i]; i++) {
        size_t n = strlen(kPrefixes[i]);
        if (!strncmp(p, kPrefixes[i], n) && (p[n] == '/' || p[n] == 0)) return 1;
    }
    return 0;
}

/* 把路径重写进暂存区，返回新地址；不需要/无法重写返回 0 */
static unsigned long remap_path(pid_t pid, const char *buf, size_t avail,
                               unsigned long scratch_addr)
{
    char path[PATH_MAX];
    if (avail == 0 || avail >= sizeof(path)) return 0;
    memcpy(path, buf, avail);
    path[avail] = 0;
    if (path[0] != '/') return 0;
    if (path[1] == '.' ) return 0;      /* 相对绕行 */
    if (!should_remap(path)) return 0;

    char mapped[PATH_MAX * 2];
    int n = snprintf(mapped, sizeof(mapped), "%s%s", g_root, path);
    if (n <= 0 || (size_t)n >= sizeof(mapped)) return 0;
    if (access(mapped, F_OK) != 0) {
        /* 根里没有这个文件：保持原样，让它自然失败，便于定位缺件 */
        if (g_debug) fprintf(stderr, "[nexec] miss  %s\n", path);
        return 0;
    }
    if (write_mem(pid, (void *)(uintptr_t)scratch_addr, mapped, (size_t)n + 1) != 0) return 0;
    if (g_debug) fprintf(stderr, "[nexec] %s -> %s\n", path, mapped);
    return scratch_addr;
}

/* 各 syscall 的 path 参数位置；-1 表示不处理 */
static int path_arg_index(long nr)
{
#if defined(__aarch64__)
    switch (nr) {
    case SYS_OPENAT: case SYS_OPENAT2: case SYS_NEWFSTATAT: case SYS_STATX:
    case SYS_READLINKAT: case SYS_FACCESSAT: case SYS_FACCESSAT2:
    case SYS_EXECVEAT: case SYS_UNLINKAT: case SYS_MKDIRAT:
        return 1;
    case SYS_EXECVE: case SYS_CHDIR:
        return 0;
    default:
        return -1;
    }
#else
    switch (nr) {
    case SYS_OPENAT: case SYS_OPENAT2: case SYS_NEWFSTATAT: case SYS_STATX:
    case SYS_READLINKAT: case SYS_FACCESSAT: case SYS_FACCESSAT2:
    case SYS_EXECVEAT: case SYS_UNLINKAT: case SYS_MKDIRAT:
        return 1;
    case SYS_EXECVE: case SYS_CHDIR: case SYS_OPEN: case SYS_ACCESS:
    case SYS_STAT: case SYS_LSTAT: case SYS_READLINK:
        return 0;
    default:
        return -1;
    }
#endif
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: nexec --root <盒根> <程序> [参数...]\n");
        return 2;
    }
    int i = 1;
    const char *root = getenv("NEXEC_ROOT");
    while (i < argc && argv[i][0] == '-') {
        if (!strcmp(argv[i], "--root") && i + 1 < argc) { root = argv[i + 1]; i += 2; continue; }
        if (!strcmp(argv[i], "--debug")) { g_debug = 1; i++; continue; }
        if (!strcmp(argv[i], "--cwd") && i + 1 < argc) { g_cwd = argv[i + 1]; i += 2; continue; }
        if (!strcmp(argv[i], "--no-follow")) { g_follow = 0; i++; continue; }
        if (!strcmp(argv[i], "--fake")) { g_fake = 1; i++; continue; }
        break;
    }
    if (!root) { fprintf(stderr, "nexec: 缺少 --root\n"); return 2; }
    if (i >= argc) { fprintf(stderr, "nexec: 缺少要执行的程序\n"); return 2; }
    snprintf(g_root, sizeof(g_root), "%s", root);
    if (getenv("NEXEC_FAKE")) g_fake = 1;
    if (getenv("NEXEC_DEBUG")) { int lv = atoi(getenv("NEXEC_DEBUG")); if (lv > g_debug) g_debug = lv; }

    /* 目标程序本身也可能在盒根里 */
    char target[PATH_MAX * 2];
    if (argv[i][0] == '/' && should_remap(argv[i])) {
        snprintf(target, sizeof(target), "%s%s", g_root, argv[i]);
        if (access(target, X_OK) == 0) argv[i] = strdup(target);
    }

    pid_t pid = fork();
    if (pid < 0) { perror("fork"); return 1; }
    if (pid == 0) {
        if (g_cwd && chdir(g_cwd) != 0) fprintf(stderr, "[nexec] chdir %s: %s\n", g_cwd, strerror(errno));
        if (ptrace(PTRACE_TRACEME, 0, 0, 0) < 0) _exit(127);
        execv(argv[i], &argv[i]);
        fprintf(stderr, "nexec: exec %s 失败: %s\n", argv[i], strerror(errno));
        _exit(127);
    }

    int status = 0;
    g_main_pid = pid;
    waitpid(pid, &status, 0);
    if (g_debug) fprintf(stderr, "[nexec] first stop status=%x\n", status);
    if (!WIFSTOPPED(status)) return 1;
    /* exec 成功后的第一个 SIGTRAP：先建暂存区 */
    if (g_debug) fprintf(stderr, "[nexec] reserving scratch\n");
    if (reserve_scratch(pid) != 0 && g_debug) fprintf(stderr, "[nexec] 暂存区预留失败，退化直通\n");

    long opts = PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL;
    if (g_follow) opts |= PTRACE_O_TRACEFORK | PTRACE_O_TRACEVFORK | PTRACE_O_TRACECLONE;
    ptrace(PTRACE_SETOPTIONS, pid, 0, (void *)(uintptr_t)opts);

    /* exec 的 SIGTRAP 落在 execve 内部，恢复后先到的是 execve 的退出停；
       相位从这里开始算，否则每次都在 syscall 退出时去改参数（无效）。 */
    int entering = 0;
    if (g_debug) fprintf(stderr, "[nexec] loop start\n");
    for (;;) {
        ptrace(PTRACE_SYSCALL, pid, 0, 0);
        pid_t wpid = waitpid(-1, &status, __WALL);
        if (wpid < 0) {
            if (g_debug) perror("[nexec] waitpid");
            break;
        }
        pid = wpid;
        if (g_debug) fprintf(stderr, "[nexec] wait status=%x stopped=%d sig=%d exit=%d\n", status, WIFSTOPPED(status), WIFSTOPPED(status)?WSTOPSIG(status):0, WIFEXITED(status)?WEXITSTATUS(status):-1);
        if (WIFEXITED(status)) {
            if (g_debug) fprintf(stderr, "[nexec] pid %d exit %d\n", (int)wpid, WEXITSTATUS(status));
            if (wpid == g_main_pid) return WEXITSTATUS(status);
            continue;              /* 子服务退出不影响主进程 */
        }
        if (WIFSIGNALED(status)) {
            if (g_debug) fprintf(stderr, "[nexec] pid %d killed by %d\n", (int)wpid, WTERMSIG(status));
            if (wpid == g_main_pid) return 128 + WTERMSIG(status);
            continue;
        }
        if (!WIFSTOPPED(status)) continue;
        int sig = WSTOPSIG(status);
        if (g_debug > 1) fprintf(stderr, "[nexec] stop sig=%d event=%d entering=%d\n", sig, (int)(status >> 16), entering);
        int ev = (int)(status >> 16);
        if (ev == PTRACE_EVENT_FORK || ev == PTRACE_EVENT_VFORK || ev == PTRACE_EVENT_CLONE) {
            unsigned long newpid = 0;
            ptrace(PTRACE_GETEVENTMSG, pid, 0, &newpid);
            if (newpid) {
                long o2 = PTRACE_O_TRACEEXEC | PTRACE_O_EXITKILL;
                if (g_follow) o2 |= PTRACE_O_TRACEFORK | PTRACE_O_TRACEVFORK | PTRACE_O_TRACECLONE;
                ptrace(PTRACE_SETOPTIONS, (pid_t)newpid, 0, (void *)(uintptr_t)o2);
                if (g_debug) fprintf(stderr, "[nexec] fork -> %lu\n", newpid);
            }
            continue;
        }
        if (sig != SIGTRAP && sig != SIGSTOP) {
            /* 把真实信号转交给子进程 */
            ptrace(PTRACE_SYSCALL, pid, 0, sig);
            waitpid(pid, &status, __WALL);
            if (WIFEXITED(status)) return WEXITSTATUS(status);
            if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
            entering = 1;       /* 信号插入会打乱进入/退出配对 */
            continue;
        }

#if defined(__aarch64__)
        struct user_pt_regs regs;
#else
        struct user_regs_struct regs;
#endif
        if (nexec_getregs(pid, &regs) < 0) { if (g_debug) perror("[nexec] getregs"); break; }
        long nr = (long)REG_NR;
        int is_entry = entering;
        struct nexec_syscall_info si;
        memset(&si, 0, sizeof(si));
        long si_ret = ptrace(PTRACE_GET_SYSCALL_INFO, pid, (void *)sizeof(si), &si);
        if (g_debug >= 2) fprintf(stderr, "[nexec] info ret=%ld op=%d\n", si_ret, (int)si.op);
        /* 有的内核（容器/gVisor 之类）对 GET_SYSCALL_INFO 只回 24 字节且 op=0，
           这时不能靠「进入/退出交替」——exec 的 PTRACE_EVENT_EXEC 会多插一个停，
           相位一错就整轮把参数改在退出侧，等于没改（真机上表现为 open 仍 ENOENT）。
           硬判据：内核在 syscall 入口停时必定把返回寄存器写成 -ENOSYS。 */
        int fe = take_force_exit(pid);
        if (take_force(pid)) is_entry = 1;
        if (fe) is_entry = 0;
        if (si_ret > 0 && si.op >= 1 && si.op <= 3) {
            is_entry = (si.op == PTRACE_SYSCALL_INFO_ENTRY);
            if (is_entry) nr = (long)si.u.entry.nr;
        } else {
            is_entry = (GET_RET(regs) == -ENOSYS);
            if (!is_entry && GET_RET(regs) == -ENOSYS) nr = (long)REG_NR;
        }
        if (g_debug >= 2 && is_entry) fprintf(stderr, "[nexec] entry nr=%ld\n", nr);
        /* 伪造特权 syscall：不能直接改返回值（内核执行时会覆盖 rax），
           改成调用一个无害的 getpid，再在它的退出停里把返回值抹成 0 */
        if (is_entry && g_fake && fake_zero_syscall(nr)) {
            const long harmless = SYS_getpid;
            SET_NR(regs, harmless);
            if (nexec_setregs(pid, &regs) == 0) {
                force_exit(pid);
                if (g_debug) fprintf(stderr, "[nexec] fake-entry nr=%ld -> getpid\n", nr);
                entering = !entering;
                continue;
            }
        }
        if (!is_entry && fe) {
            /* 伪造 syscall 的退出停：把 getpid 的返回值抹成 0（成功） */
            SET_RET(regs, 0);
            nexec_setregs(pid, &regs);
            if (g_debug) fprintf(stderr, "[nexec] fake-exit ret=0\n");
            entering = !entering;
            continue;
        }
        if (is_entry) {
            int idx = path_arg_index(nr);
            if (idx >= 0) {
                unsigned long argp = (unsigned long)GET_ARG(regs, idx);
                if (argp) {
                    /* openat 的 dirfd 为 AT_FDCWD 时才看绝对路径 */
                    char buf[PATH_MAX];
                    if (read_mem(pid, (void *)(uintptr_t)argp, buf, sizeof(buf) - 1) == 0) {
                        size_t len = strnlen(buf, sizeof(buf) - 1);
                        unsigned long scratch = (GET_SP & ~0xFUL) - 2048;
                        unsigned long np = remap_path(pid, buf, len, scratch);
                        if (np) {
                            SET_ARG(regs, idx, np);
                            nexec_setregs(pid, &regs);
                        }
                    }
                }
            }
        }
        if (g_debug >= 2) {
            /* 退出侧打印返回值，确认改写后的 syscall 到底成没成 */
            if (!is_entry) fprintf(stderr, "[nexec] exit nr=%ld ret=%ld\n", nr, (long)GET_ARG(regs, 0));
        }
        entering = !entering;
    }
    return 0;
}