/* SPDX-License-Identifier: GPL-3.0-or-later */
/* seccomp_guard.h —— 被 SELinux/seccomp 拦下的系统调用，在这里自愈。
 *
 * 背景：本机是普通应用，内核给 app 域的 seccomp 过滤器会直接杀掉调用了
 * "未允许" 系统调用的进程（SIGSYS，退出码 128+31=159）。我们自己的
 * 二进制（合成器、init、各 shim）在真机上因此一启动就死，日志里只剩
 * 一个 rc=159，看不出到底死在哪儿。
 *
 * 这里装一个 SIGSYS 处理函数：把被拦的那条系统调用当成"内核不认"，
 * 返回 -ENOSYS 并跳过该指令，进程继续跑；同时把编号打到 stderr 一次。
 * 于是同一个二进制在真机上不再被一击必杀，我们也能读到到底是哪几条
 * 被拦（哪些功能必须换写法）。
 *
 * 用法：在 main 开头调 seccomp_guard_install();
 */
#ifndef ORTUI_SECCOMP_GUARD_H
#define ORTUI_SECCOMP_GUARD_H

#define _GNU_SOURCE 1
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <ucontext.h>
#include <errno.h>

static unsigned char g_seen_syscall[512];

static void seccomp_guard_log(const char *tag, long nr)
{
    char b[128];
    int n = 0;
    const char *p = tag;
    while (*p && n < 90) b[n++] = *p++;
    if (nr >= 0) {
        char d[24];
        int k = 0;
        long v = nr;
        if (v == 0) d[k++] = '0';
        char t[24];
        int j = 0;
        while (v > 0 && j < 23) { t[j++] = (char)('0' + v % 10); v /= 10; }
        while (j > 0) d[k++] = t[--j];
        b[n++] = ' ';
        for (int i = 0; i < k; i++) b[n++] = d[i];
    }
    b[n++] = '\n';
    ssize_t w = write(2, b, (size_t)n);
    (void)w;
}

static void seccomp_guard_handler(int sig, siginfo_t *si, void *ucp)
{
    (void)sig;
    ucontext_t *uc = (ucontext_t *)ucp;
    long nr = -1;

    (void)si;
#if defined(__aarch64__)
    nr = (long)uc->uc_mcontext.regs[8];          /* x8 = syscall 编号 */
    uc->uc_mcontext.regs[0] = (unsigned long)(-ENOSYS);
    uc->uc_mcontext.pc += 4;                     /* svc #0 是 4 字节 */
#elif defined(__x86_64__)
    nr = (long)uc->uc_mcontext.gregs[REG_RAX];
    uc->uc_mcontext.gregs[REG_RAX] = (unsigned long)(-ENOSYS);
    uc->uc_mcontext.gregs[REG_RIP] += 2;         /* syscall 指令 2 字节 */
#elif defined(__i386__)
    nr = (long)uc->uc_mcontext.gregs[REG_EAX];
    uc->uc_mcontext.gregs[REG_EAX] = (unsigned long)(-ENOSYS);
    uc->uc_mcontext.gregs[REG_EIP] += 2;
#elif defined(__arm__)
    nr = (long)uc->uc_mcontext.arm_r7;
    uc->uc_mcontext.arm_r0 = (unsigned long)(-ENOSYS);
    uc->uc_mcontext.arm_pc += 4;
#else
    (void)uc;
#endif
    /* 每条只报一次，免得刷屏 */
    if (nr >= 0 && nr < 512 && !g_seen_syscall[nr]) {
        g_seen_syscall[nr] = 1;
        seccomp_guard_log("[seccomp] 被拦的系统调用 nr=", nr);
    }
}

static int seccomp_guard_install(void)
{
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = seccomp_guard_handler;
    sa.sa_flags = SA_SIGINFO | SA_RESTART | SA_NODEFER;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGSYS, &sa, NULL) != 0) return -1;
    return 0;
}

#endif /* ORTUI_SECCOMP_GUARD_H */