// SPDX-License-Identifier: GPL-2.0
/*
 * ortshim — 无特权 rootfs 引擎的追踪器。
 *
 * 不开虚拟机、不要 root、不装内核模块：fork 一个子进程，ptrace 住它的 syscall，
 * 把「绝对路径」按虚拟根重写回子进程的栈上再放行。客机看到的是完整 rootfs，
 * 内核看到的仍然是一个普通应用进程。
 *
 * 规则只有一条：目标路径在 rootfs 里存在才改写到 rootfs，否则原样放行。
 * 这样 /proc、/sys、/dev/null 这些必须用宿主的东西不会被劫持。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <elf.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/user.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__aarch64__)
#  include <sys/uio.h>
#  define REG_NR(r)  ((r).regs[8])
#  define REG_RET(r) ((r).regs[0])
#  define ARG(r, i)  ((r).regs[i])
#  define SETARG(r, i, v) ((r).regs[i] = (v))
#  define SP(r) ((r).sp)
#elif defined(__x86_64__)
#  include <sys/uio.h>
#  define REG_NR(r)  ((r).orig_rax)
#  define REG_RET(r) ((r).rax)
#  define ARG(r, i)  ((i) == 0 ? (r).rdi : (i) == 1 ? (r).rsi : (i) == 2 ? (r).rdx : \
                      (i) == 3 ? (r).r10 : (i) == 4 ? (r).r8 : (r).r9)
#  define SETARG(r, i, v) do { if ((i) == 0) (r).rdi = (v); else if ((i) == 1) (r).rsi = (v); \
        else if ((i) == 2) (r).rdx = (v); else if ((i) == 3) (r).r10 = (v); \
        else if ((i) == 4) (r).r8 = (v); else (r).r9 = (v); } while (0)
#  define SP(r) ((r).rsp)
#else
#  error "ortshim: 只支持 aarch64 与 x86_64"
#endif

#ifndef __NR_openat2
#  if defined(__aarch64__)
#    define __NR_openat2 437
#  else
#    define __NR_openat2 437
#  endif
#endif

/* bionic 没有 PTRACE_GETREGS/SETREGS，统一走 GETREGSET + NT_PRSTATUS。 */
static int get_regs(pid_t pid, struct user_regs_struct *r)
{
	struct iovec io = { r, sizeof(*r) };
	return ptrace(PTRACE_GETREGSET, pid, (void *)(long)NT_PRSTATUS, &io);
}

static int set_regs(pid_t pid, struct user_regs_struct *r)
{
	struct iovec io = { r, sizeof(*r) };
	return ptrace(PTRACE_SETREGSET, pid, (void *)(long)NT_PRSTATUS, &io);
}

static const char *g_root;
static size_t g_root_len;
static pid_t g_child;

/* 这些前缀永远交给宿主：路径重写它们没有意义，而且会把手机关机。 */
static const char *g_keep[] = {"/proc", "/sys", "/dev", "/system", "/vendor", "/apex", NULL};

struct rule {
	long nr;
	int path_arg; /* 0..5 */
	int dirfd_arg; /* -1 表示没有 dirfd */
};

#if defined(__aarch64__)
static const struct rule g_rules[] = {
	{56, 1, 0},   /* openat */
	{437, 1, 0},  /* openat2 */
	{79, 1, 0},   /* newfstatat */
	{48, 1, 0},   /* faccessat */
	{78, 1, 0},   /* readlinkat */
	{34, 1, 0},   /* mkdirat */
	{35, 1, 0},   /* unlinkat */
	{38, 1, 0},   /* renameat */
	{276, 1, 0},  /* renameat2 */
	{53, 1, 0},   /* fchmodat */
	{54, 1, 0},   /* fchownat */
	{88, 1, 0},   /* utimensat */
	{36, 1, 0},   /* symlinkat */
	{221, 0, -1}, /* execve */
	{49, 0, -1},  /* chdir */

	{43, 0, -1},  /* statfs */
	{45, 0, -1},  /* truncate */
	{52, 0, -1},  /* fchmod */
	{55, 0, -1},  /* fchown */
	{82, 0, -1},  /* rename */
	{83, 0, -1},  /* mkdir */
	{87, 0, -1},  /* unlink */
	{89, 0, -1},  /* readlink */
	{90, 0, -1},  /* chmod */
	{91, 0, -1},  /* chown */

	{33, 1, 0},   /* mknodat */
};
#else
static const struct rule g_rules[] = {
	{257, 1, 0},  /* openat */
	{437, 1, 0},  /* openat2 */
	{262, 1, 0},  /* newfstatat */
	{269, 1, 0},  /* faccessat */
	{267, 1, 0},  /* readlinkat */
	{258, 1, 0},  /* mkdirat */
	{263, 1, 0},  /* unlinkat */
	{264, 1, 0},  /* renameat */
	{316, 1, 0},  /* renameat2 */
	{268, 1, 0},  /* fchmodat */
	{260, 1, 0},  /* fchownat */
	{280, 1, 0},  /* utimensat */
	{266, 1, 0},  /* symlinkat */
	{59, 0, -1},  /* execve */
	{80, 0, -1},  /* chdir */

	{137, 0, -1}, /* statfs */
	{76, 0, -1},  /* truncate */
	{90, 0, -1},  /* chmod */
	{92, 0, -1},  /* chown */
	{82, 0, -1},  /* rename */
	{83, 0, -1},  /* mkdir */
	{87, 0, -1},  /* unlink */
	{89, 0, -1},  /* readlink */
	{2, 0, -1},   /* open */
	{4, 0, -1},   /* stat */
	{6, 0, -1},   /* lstat */
	{21, 0, -1},  /* access */
};
#endif

static int kept(const char *path)
{
	for (int i = 0; g_keep[i]; i++) {
		size_t n = strlen(g_keep[i]);
		if (!strncmp(path, g_keep[i], n) && (path[n] == '\0' || path[n] == '/'))
			return 1;
	}
	return 0;
}

static int read_path(pid_t pid, unsigned long addr, char *out, size_t cap)
{
	size_t got = 0;
	while (got + 1 < cap) {
		errno = 0;
		long word = ptrace(PTRACE_PEEKDATA, pid, addr + got, NULL);
		if (errno)
			return -1;
		memcpy(out + got, &word, sizeof(word));
		for (size_t i = 0; i < sizeof(word); i++) {
			if (out[got + i] == '\0')
				return 0;
		}
		got += sizeof(word);
	}
	out[cap - 1] = '\0';
	return 0;
}

static int write_mem(pid_t pid, unsigned long addr, const char *data, size_t len)
{
	size_t done = 0;
	while (done < len) {
		long word = 0;
		size_t n = len - done < sizeof(word) ? len - done : sizeof(word);
		memcpy(&word, data + done, n);
		if (ptrace(PTRACE_POKEDATA, pid, addr + done, (void *)word))
			return -1;
		done += sizeof(word);
	}
	return 0;
}

/* 路径在 rootfs 里存在才改写；不存在就放行，保证 /proc 之类还能用。 */
static unsigned long rewrite(pid_t pid, unsigned long sp, unsigned long addr,
			     const char *orig, char *out, size_t cap)
{
	if (orig[0] != '/' || kept(orig))
		return addr;
	if (snprintf(out, cap, "%s%s", g_root, orig) >= (int)cap)
		return addr;
	struct stat st;
	if (stat(out, &st) != 0)
		return addr;
	size_t len = strlen(out) + 1;
	unsigned long at = (sp - len - 32) & ~15UL;
	if (write_mem(pid, at, out, len) != 0)
		return addr;
	return at;
}

int main(int argc, char **argv)
{
	if (argc < 3) {
		fprintf(stderr, "用法: ortshim <rootfs> <命令> [参数…]\n");
		return 2;
	}
	g_root = argv[1];
	g_root_len = strlen(g_root);
	pid_t pid = fork();
	if (pid < 0) {
		perror("fork");
		return 1;
	}
	if (pid == 0) {
		ptrace(PTRACE_TRACEME, 0, NULL, NULL);
		raise(SIGSTOP);
		execvp(argv[2], &argv[2]);
		perror("execvp");
		_exit(127);
	}
	g_child = pid;
	int status = 0;
	waitpid(pid, &status, 0);
	ptrace(PTRACE_SETOPTIONS, pid, NULL,
	       (void *)(PTRACE_O_TRACESYSGOOD | PTRACE_O_EXITKILL | PTRACE_O_TRACECLONE |
			PTRACE_O_TRACEFORK | PTRACE_O_TRACEVFORK));
	ptrace(PTRACE_SYSCALL, pid, NULL, NULL);

	/* 每个被追踪的 pid 各自记「这次停是进 syscall 还是出 syscall」，不能共用一份。 */
	struct task { pid_t pid; int entering; } tasks[128];
	memset(tasks, 0, sizeof(tasks));
	tasks[0].pid = g_child;
	tasks[0].entering = 1;

	char buf[4096], mapped[4096 + 512];
	while (1) {
		pid = waitpid(-1, &status, __WALL);
		if (pid < 0) {
			if (errno == EINTR)
				continue;
			break;
		}
		if (WIFEXITED(status) && pid == g_child)
			return WEXITSTATUS(status);
		if (WIFSIGNALED(status))
			break;
		int sig = 0;
		if (WIFSTOPPED(status)) {
			int st = WSTOPSIG(status);
			struct task *t = NULL;
			for (size_t i = 0; i < sizeof(tasks) / sizeof(tasks[0]); i++) {
				if (tasks[i].pid == pid) { t = &tasks[i]; break; }
				if (!tasks[i].pid) { tasks[i].pid = pid; tasks[i].entering = 1; t = &tasks[i]; break; }
			}
			if (!t) { ptrace(PTRACE_SYSCALL, pid, NULL, NULL); continue; }
			if (st == (SIGTRAP | 0x80)) {
				struct user_regs_struct regs;
				if (get_regs(pid, &regs) == 0) {
					if (t->entering) {
						long nr = REG_NR(regs);
						for (size_t i = 0; i < sizeof(g_rules) / sizeof(g_rules[0]); i++) {
							if (g_rules[i].nr != nr)
								continue;
							int ai = g_rules[i].path_arg;
							unsigned long a = ARG(regs, ai);
							if (!a || read_path(pid, a, buf, sizeof(buf)) != 0 || !buf[0])
								break;
							unsigned long moved = rewrite(pid, SP(regs), a, buf, mapped, sizeof(mapped));
							if (moved != a) {
								SETARG(regs, ai, moved);
								set_regs(pid, &regs);
							}
							break;
						}
					}
					t->entering = !t->entering;
				}
			} else if (st == SIGTRAP) {
				sig = 0; /* clone 事件继续跑 */
			} else {
				sig = st;
			}
		}
		ptrace(PTRACE_SYSCALL, pid, NULL, (void *)(long)sig);
	}
	return 0;
}
