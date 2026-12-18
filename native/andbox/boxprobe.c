/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * boxprobe —— sentry 端到端自检的客机探针（静态链接）。
 * 只做几件事：按客机路径打开 /system/build.prop、读前 32 字节、stat、access，
 * 每步打印结果，退出码为失败步数。被 sentry 接管时路径应被改写进盒子根。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <fcntl.h>
#include <unistd.h>
#include <string.h>
#include <sys/stat.h>

int main(void)
{
    int fail = 0;
    const char *p = "/system/build.prop";
    int fd = open(p, O_RDONLY);
    if (fd < 0) { printf("PROBE open %s 失败\n", p); fail++; }
    else {
        char b[33];
        ssize_t n = read(fd, b, 32);
        if (n < 0) n = 0;
        b[n] = 0;
        for (ssize_t i = 0; i < n; i++) if (b[i] == '\n') b[i] = ' ';
        printf("PROBE open %s OK 读到 %zd 字节：%s\n", p, n, b);
        close(fd);
    }
    struct stat st;
    if (stat(p, &st) != 0) { printf("PROBE stat %s 失败\n", p); fail++; }
    else printf("PROBE stat %s OK size=%lld\n", p, (long long)st.st_size);
    if (access(p, R_OK) != 0) { printf("PROBE access %s 失败\n", p); fail++; }
    else printf("PROBE access %s OK\n", p);
    return fail;
}