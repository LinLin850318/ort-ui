/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * gfxstreamd —— gfxstream 的宿主端 daemon（ASG 命令流跨进程重放入口）。
 *
 * 对标 AndVM 的 libgfxstream_backend + composer_ranchu 分工：客机侧把 EGL/GLES
 * 调用录成 ASG 命令流，经 Unix 域套接字发给宿主；本进程 decode 后打到自研软件 GL，
 * 最后把帧导出成 PPM。容器里没有独立桌面，宿主就是我们的 ortshim/宿主进程，
 * 套接字放盒子里，由 sentry 把 /dev/gfxstream.sock 改写到它。
 *
 * 协议（小端）：
 *   C→S: u32 len + len 字节 ASG 流
 *   S→C: i32 rc（0=回放成功出帧） + u32 帧数 + u32 绘制数
 *
 * 用法：gfxstreamd --sock <路径> --fb <ppm 路径> [--once]
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <signal.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>

int gfxstream_replay(const uint8_t *stream, size_t len, const char *dump_path);
extern int gfxstream_last_frames, gfxstream_last_draws;
int gfxstream_init(int w, int h);
const void *gfxstream_surface(void);

static int read_exact(int fd, void *buf, size_t len)
{
    size_t got = 0;
    while (got < len) {
        ssize_t n = read(fd, (char *)buf + got, len - got);
        if (n <= 0) return -1;
        got += (size_t)n;
    }
    return 0;
}

int main(int argc, char **argv)
{
    const char *sock = NULL, *fb = NULL;
    int once = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--sock") && i + 1 < argc) sock = argv[++i];
        else if (!strcmp(argv[i], "--fb") && i + 1 < argc) fb = argv[++i];
        else if (!strcmp(argv[i], "--once")) once = 1;
    }
    if (!sock || !fb) {
        fprintf(stderr, "用法: %s --sock <路径> --fb <ppm> [--once]\n", argv[0]);
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);

    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    if (srv < 0) { perror("socket"); return 1; }
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", sock);
    unlink(sock);
    if (bind(srv, (struct sockaddr *)&a, sizeof a) != 0) { perror("bind"); return 1; }
    chmod(sock, 0666);
    if (listen(srv, 4) != 0) { perror("listen"); return 1; }
    printf("[gfxstreamd] 监听 %s\n", sock);
    fflush(stdout);

    for (;;) {
        int c = accept(srv, NULL, NULL);
        if (c < 0) { if (errno == EINTR) continue; break; }
        uint32_t len = 0;
        int rc = -1;
        uint32_t frames = 0, draws = 0;
        if (read_exact(c, &len, 4) != 0 || len == 0 || len > (16u << 20)) {
            printf("[gfxstreamd] 帧头非法 len=%u\n", len);
        } else {
            uint8_t *buf = malloc(len);
            if (buf && read_exact(c, buf, len) == 0) {
                rc = gfxstream_replay(buf, len, fb);
                frames = (uint32_t)gfxstream_last_frames;
                draws = (uint32_t)gfxstream_last_draws;
                printf("[gfxstreamd] 收到 %u 字节流，rc=%d frames=%u draws=%u -> %s\n",
                       len, rc, frames, draws, fb);
            } else {
                printf("[gfxstreamd] 流读取不完整\n");
            }
            free(buf);
        }
        int32_t rep[3] = { rc, (int32_t)frames, (int32_t)draws };
        ssize_t w = write(c, rep, sizeof rep);
        (void)w;
        close(c);
        fflush(stdout);
        if (once) break;
    }
    close(srv);
    unlink(sock);
    return 0;
}
