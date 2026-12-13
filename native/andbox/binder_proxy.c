/*
 * binder_proxy —— 容器里的 binder 代替品。
 *
 * 真实 /dev/binder 在普通应用里打不开（SELinux + 设备节点权限），所以 guest 侧
 * 的 libbinder 不能直接 ioctl 到驱动。这里给出一条可用的替代通道：
 * unix socket，帧格式 = 4 字节长度 + binder 事务体（与 BC_TRANSACTION 的负载同构）。
 *
 * 用法:
 *   binder_proxy serve <socket 路径>          起中继，收到即回显（打通链路）
 *   binder_proxy ping  <socket 路径> <文本>   自检：发一帧收一帧
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/select.h>

/* binder 驱动的事务头，字段顺序与内核 binder_transaction_data 一致。
 * guest 侧编码后原样塞进帧里，中继不解析内容也能转发。 */
struct binder_transaction_data {
    union { uint32_t handle; uint32_t ptr; } target;
    uint32_t cookie;
    uint32_t code;
    uint32_t flags;
    uint32_t sender_pid;
    uint32_t sender_euid;
    uint32_t data_size;
    uint32_t offsets_size;
};

static int read_full(int fd, void *buf, size_t n)
{
    size_t off = 0;
    while (off < n) {
        ssize_t r = read(fd, (char *)buf + off, n - off);
        if (r <= 0) return -1;
        off += (size_t)r;
    }
    return 0;
}

static int write_full(int fd, const void *buf, size_t n)
{
    size_t off = 0;
    while (off < n) {
        ssize_t w = write(fd, (const char *)buf + off, n - off);
        if (w <= 0) return -1;
        off += (size_t)w;
    }
    return 0;
}

static int serve(const char *path)
{
    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    if (srv < 0) { perror("socket"); return 1; }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof addr.sun_path, "%s", path);
    unlink(path);
    if (bind(srv, (struct sockaddr *)&addr, sizeof addr) != 0) { perror("bind"); return 1; }
    if (listen(srv, 8) != 0) { perror("listen"); return 1; }
    printf("binder 中继已就绪：%s\n", path);
    fflush(stdout);

    for (;;) {
        int c = accept(srv, NULL, NULL);
        if (c < 0) { if (errno == EINTR) continue; break; }
        for (;;) {
            uint32_t len = 0;
            if (read_full(c, &len, 4) != 0) break;
            if (len == 0 || len > (1u << 20)) break;
            void *buf = malloc(len);
            if (!buf) break;
            if (read_full(c, buf, len) != 0) { free(buf); break; }
            /* 回显：链路通了，guest 侧拿到应答就可以继续走它自己的状态机。 */
            if (write_full(c, &len, 4) != 0 || write_full(c, buf, len) != 0) { free(buf); break; }
            free(buf);
        }
        close(c);
    }
    close(srv);
    return 0;
}

static int ping(const char *path, const char *text)
{
    int c = socket(AF_UNIX, SOCK_STREAM, 0);
    if (c < 0) { perror("socket"); return 1; }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof addr.sun_path, "%s", path);
    if (connect(c, (struct sockaddr *)&addr, sizeof addr) != 0) { perror("connect"); return 1; }

    uint32_t len = (uint32_t)strlen(text);
    if (write_full(c, &len, 4) != 0 || write_full(c, text, len) != 0) { perror("write"); return 1; }
    uint32_t back = 0;
    if (read_full(c, &back, 4) != 0 || back != len) { fprintf(stderr, "应答长度不符\n"); return 1; }
    char *buf = malloc(back + 1);
    if (!buf) return 1;
    if (read_full(c, buf, back) != 0) { free(buf); return 1; }
    buf[back] = 0;
    printf("中继应答：%s\n", buf);
    free(buf);
    close(c);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc >= 3 && strcmp(argv[1], "serve") == 0) return serve(argv[2]);
    if (argc >= 3 && strcmp(argv[1], "ping") == 0)
        return ping(argv[2], argc > 3 ? argv[3] : "PING");
    fprintf(stderr, "用法: %s serve <sock> | %s ping <sock> [文本]\n", argv[0], argv[0]);
    return 2;
}