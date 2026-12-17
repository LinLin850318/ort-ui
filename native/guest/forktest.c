/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * forktest —— 量一下这台机器实际能同时挂多少个进程。
 *
 * 为什么需要它：容器路线里 guest 的 zygote 一次 fork 几十上百个 app 进程，
 * 而部分 ROM 在开发者选项里给了"后台进程限制 / 子进程限制"这类开关，
 * 超限的进程会被直接杀掉。这个工具把上限量出来，界面据此提示用户去关。
 *
 * 输出（一行一条，便于 Kotlin 侧解析）：
 *   rlimit_nproc=soft/hard
 *   forked=N alive=M fail=E
 *   threads=T
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <signal.h>
#include <sys/wait.h>
#include <sys/resource.h>
#include <dirent.h>
#include <errno.h>

static int count_threads(void)
{
    DIR *d = opendir("/proc/self/task");
    if (!d) return -1;
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d))) if (e->d_name[0] != '.') n++;
    closedir(d);
    return n;
}

int main(int argc, char **argv)
{
    int want = argc > 1 ? atoi(argv[1]) : 128;
    int secs = argc > 2 ? atoi(argv[2]) : 4;
    if (want <= 0) want = 128;
    if (want > 1024) want = 1024;

    struct rlimit rl;
    memset(&rl, 0, sizeof rl);
    if (getrlimit(RLIMIT_NPROC, &rl) == 0) {
        unsigned long long s = (unsigned long long)rl.rlim_cur;
        unsigned long long h = (unsigned long long)rl.rlim_max;
        printf("rlimit_nproc=%llu/%llu\n", s, h);
        /* soft 往往远小于 hard，能抬就抬到 hard */
        if (rl.rlim_cur != RLIM_INFINITY && rl.rlim_cur < rl.rlim_max) {
            struct rlimit up = rl;
            up.rlim_cur = rl.rlim_max;
            if (setrlimit(RLIMIT_NPROC, &up) == 0)
                printf("rlimit_raise=ok\n");
            else
                printf("rlimit_raise=fail errno=%d\n", errno);
        }
    } else {
        printf("rlimit_nproc=unknown\n");
    }

    pid_t *pids = calloc((size_t)want, sizeof(pid_t));
    if (!pids) { printf("forked=0 alive=0 fail=%d\n", want); return 1; }

    int ok = 0, fail = 0;
    for (int i = 0; i < want; i++) {
        pid_t p = fork();
        if (p == 0) {
            /* 子进程：睡一会儿，父进程在这段时间里统计存活 */
            sleep((unsigned)secs);
            _exit(0);
        }
        if (p > 0) pids[ok++] = p;
        else fail++;
    }

    int alive = 0;
    for (int i = 0; i < ok; i++) {
        if (pids[i] > 0 && kill(pids[i], 0) == 0) alive++;
    }
    printf("forked=%d alive=%d fail=%d\n", ok, alive, fail);
    printf("threads=%d\n", count_threads());

    for (int i = 0; i < ok; i++) if (pids[i] > 0) kill(pids[i], SIGKILL);
    for (int i = 0; i < ok; i++) if (pids[i] > 0) waitpid(pids[i], NULL, 0);
    free(pids);
    return 0;
}
