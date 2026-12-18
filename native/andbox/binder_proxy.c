/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * binder_proxy —— 容器内的最小 binder。
 *
 * 背景：普通应用打不开 /dev/binder（SELinux + 设备节点权限），而 guest 的
 * servicemanager / SurfaceFlinger / app 之间全靠 binder 说话。这里在用户态
 * 复刻它需要的那一小撮语义：服务注册、按名查找、事务投递、同步应答。
 *
 * 通道：unix socket。帧：u32 长度 | 负载；负载以 u32 操作码开头，参数 4 字节对齐。
 *
 * 操作码
 *   0x01 TRANSACT  u32 handle | u32 code | u32 datalen | data
 *   0x02 REPLY     u32 code | u32 datalen | data        （回最近一次收到的事务）
 *   0x03 REGISTER  u32 namelen | name -> handle
 *   0x04 LOOKUP    u32 namelen | name -> handle（0 表示没有）
 *   0x05 PING      text -> 原样回
 *   0x80 RESULT    u32 status | u32 datalen | data      （对请求的应答）
 *   0x81 INCOMING  u32 handle | u32 code | u32 datalen | data | u32 sender
 *
 * 语义等价于"context manager + 一次同步 transact"，足以让两个 guest 进程跑通
 * addService / getService / transact / reply 的闭环。
 *
 * 用法:
 *   binder_proxy serve <socket>                          起服务端
 *   binder_proxy ping  <socket> [文本]                   链路自检
 *   binder_proxy reg   <socket> <名字>                   注册，打印 handle
 *   binder_proxy get   <socket> <名字>                   查找，打印 handle
 *   binder_proxy call  <socket> <handle> <code> <文本>   同步事务，打印应答
 *   binder_proxy listen <socket>                         当服务：收事务回 OK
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
#include <poll.h>

#define OP_TRANSACT 0x01
#define OP_REPLY    0x02
#define OP_REGISTER 0x03
#define OP_LOOKUP   0x04
#define OP_PING     0x05
#define OP_RESULT   0x80
#define OP_INCOMING 0x81

#define MAX_CONN 32
#define MAX_NAME 128
#define MAX_OBJ  64

struct obj { char name[MAX_NAME]; uint32_t handle; int owner; };
static struct obj g_obj[MAX_OBJ];
static int g_nobj;
static uint32_t g_next_handle = 1;

struct conn {
    int fd;
    uint32_t last_handle;
    uint32_t last_code;
};

static int read_full(int fd, void *b, size_t n)
{ size_t o = 0; while (o < n) { ssize_t r = read(fd, (char *)b + o, n - o); if (r <= 0) return -1; o += (size_t)r; } return 0; }

static int write_full(int fd, const void *b, size_t n)
{ size_t o = 0; while (o < n) { ssize_t w = write(fd, (const char *)b + o, n - o); if (w <= 0) return -1; o += (size_t)w; } return 0; }

static int send_packet(int fd, uint32_t op, const void *data, uint32_t len)
{
    uint32_t total = 4 + len;
    if (write_full(fd, &total, 4) != 0) return -1;
    if (write_full(fd, &op, 4) != 0) return -1;
    return len ? write_full(fd, data, len) : 0;
}

static void drop_owner(int idx)
{
    for (int i = 0; i < g_nobj; i++) {
        if (g_obj[i].owner != idx) continue;
        printf("binder: 连接 #%d 断开，注销 %s\n", idx, g_obj[i].name);
        fflush(stdout);
        g_obj[i] = g_obj[--g_nobj];
        i--;
    }
}

static int find_obj(const char *name)
{
    for (int i = 0; i < g_nobj; i++)
        if (!strcmp(g_obj[i].name, name)) return i;
    return -1;
}

static int find_handle(uint32_t h)
{
    for (int i = 0; i < g_nobj; i++)
        if (g_obj[i].handle == h) return i;
    return -1;
}

static void handle(struct conn *cs, int idx, const uint8_t *buf, uint32_t len, struct conn *all, int nall)
{
    if (len < 4) return;
    uint32_t op;
    memcpy(&op, buf, 4);
    const uint8_t *p = buf + 4;
    uint32_t rest = len - 4;

    switch (op) {
    case OP_PING:
        send_packet(cs->fd, OP_RESULT, p, rest);
        break;
    case OP_REGISTER: {
        if (rest < 4) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        uint32_t n; memcpy(&n, p, 4);
        if (n >= MAX_NAME || rest < 4 + n) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        char name[MAX_NAME]; memcpy(name, p + 4, n); name[n] = 0;
        int e = find_obj(name);
        uint32_t h;
        if (e >= 0 && g_obj[e].owner == idx) h = g_obj[e].handle;
        else if (g_nobj >= MAX_OBJ) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        else {
            h = g_next_handle++;
            strncpy(g_obj[g_nobj].name, name, MAX_NAME - 1);
            g_obj[g_nobj].name[MAX_NAME - 1] = 0;
            g_obj[g_nobj].handle = h;
            g_obj[g_nobj].owner = idx;
            g_nobj++;
        }
        send_packet(cs->fd, OP_RESULT, &h, 4);
        break;
    }
    case OP_LOOKUP: {
        uint32_t n = 0, h = 0;
        if (rest >= 4) {
            memcpy(&n, p, 4);
            if (n < MAX_NAME && rest >= 4 + n) {
                char name[MAX_NAME]; memcpy(name, p + 4, n); name[n] = 0;
                int e = find_obj(name);
                if (e >= 0) h = g_obj[e].handle;
            }
        }
        send_packet(cs->fd, OP_RESULT, &h, 4);
        break;
    }
    case OP_TRANSACT: {
        if (rest < 12) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        uint32_t h, code, dl;
        memcpy(&h, p, 4); memcpy(&code, p + 4, 4); memcpy(&dl, p + 8, 4);
        if (rest < 12 + dl) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        int e = find_handle(h);
        if (e < 0) {
            uint32_t status = 0xffffffffu;   /* 与 binder 的 -ENOENT 对应 */
            send_packet(cs->fd, OP_RESULT, &status, 4);
            return;
        }
        cs->last_handle = h;
        cs->last_code = code;
        uint32_t head[3] = { h, code, dl };
        uint32_t total = 4 + sizeof head + dl + 4;
        uint8_t *out = malloc(total);
        if (!out) return;
        uint32_t op2 = OP_INCOMING;
        memcpy(out, &op2, 4);
        memcpy(out + 4, head, sizeof head);
        if (dl) memcpy(out + 16, p + 12, dl);
        uint32_t sender = (uint32_t)idx;
        memcpy(out + 16 + dl, &sender, 4);
        send_frame: ;
        { uint32_t t2 = total; if (write_full(all[g_obj[e].owner].fd, &t2, 4) == 0) write_full(all[g_obj[e].owner].fd, out, total); }
        free(out);
        break;
    }
    case OP_REPLY: {
        if (rest < 8) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        uint32_t code, dl;
        memcpy(&code, p, 4); memcpy(&dl, p + 4, 4);
        if (rest < 8 + dl) return;
        int target = -1;
        for (int i = 0; i < nall; i++) {
            if (i == idx || all[i].last_handle == 0) continue;
            int e = find_handle(all[i].last_handle);
            if (e >= 0 && g_obj[e].owner == idx) { target = i; break; }
        }
        if (target < 0) { send_packet(cs->fd, OP_RESULT, NULL, 0); return; }
        uint32_t head[2] = { 0, dl };
        uint8_t *out = malloc(4 + sizeof head + dl);
        if (!out) return;
        uint32_t op2 = OP_RESULT;
        memcpy(out, &op2, 4);
        memcpy(out + 4, head, sizeof head);
        if (dl) memcpy(out + 12, p + 8, dl);
        uint32_t total = 4 + sizeof head + dl;
        { uint32_t t2 = total; if (write_full(all[target].fd, &t2, 4) == 0) write_full(all[target].fd, out, total); }
        free(out);
        break;
    }
    default:
        send_packet(cs->fd, OP_RESULT, NULL, 0);
    }
}

static int serve(const char *path)
{
    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    if (srv < 0) { perror("socket"); return 1; }
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    unlink(path);
    if (bind(srv, (struct sockaddr *)&a, sizeof a) != 0) { perror("bind"); return 1; }
    if (listen(srv, 16) != 0) { perror("listen"); return 1; }
    printf("binder 服务端就绪：%s\n", path);
    fflush(stdout);

    struct conn cs[MAX_CONN];
    int n = 0;
    memset(cs, 0, sizeof cs);

    for (;;) {
        struct pollfd pf[MAX_CONN + 1];
        memset(pf, 0, sizeof pf);
        pf[0].fd = srv; pf[0].events = POLLIN;
        for (int i = 0; i < n; i++) { pf[i + 1].fd = cs[i].fd; pf[i + 1].events = POLLIN; }
        if (poll(pf, (nfds_t)n + 1, 1000) < 0) { if (errno == EINTR) continue; break; }

        if (pf[0].revents & POLLIN) {
            int c = accept(srv, NULL, NULL);
            if (c >= 0 && n < MAX_CONN) { cs[n].fd = c; cs[n].last_handle = 0; n++; }
            else if (c >= 0) close(c);
            continue;   /* 新连接这一轮不参与 revents 判断，下一轮重建 pf */
        }
        for (int i = 0; i < n; i++) {
            if (!(pf[i + 1].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            uint32_t len;
            if (read_full(cs[i].fd, &len, 4) != 0 || len == 0 || len > (1u << 20)) {
                close(cs[i].fd);
                cs[i] = cs[n - 1];
                n--;
                i--;
                continue;
            }
            uint8_t *buf = malloc(len);
            if (!buf || read_full(cs[i].fd, buf, len) != 0) {
                free(buf); close(cs[i].fd); cs[i] = cs[n - 1]; n--; i--; continue;
            }
            handle(&cs[i], i, buf, len, cs, n);
            free(buf);
        }
    }
    return 0;
}

/* ---------------- 客户端 ---------------- */

static int connect_to(const char *path)
{
    int c = socket(AF_UNIX, SOCK_STREAM, 0);
    if (c < 0) { perror("socket"); return -1; }
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    if (connect(c, (struct sockaddr *)&a, sizeof a) != 0) { perror("connect"); close(c); return -1; }
    return c;
}

static int recv_packet(int c, uint32_t *op, uint8_t *data, uint32_t cap)
{
    uint32_t len;
    if (read_full(c, &len, 4) != 0 || len < 4 || len > cap) return -1;
    uint8_t *buf = malloc(len);
    if (!buf || read_full(c, buf, len) != 0) { free(buf); return -1; }
    memcpy(op, buf, 4);
    memcpy(data, buf + 4, len - 4);
    free(buf);
    return (int)(len - 4);
}

static int cmd_ping(const char *path, const char *text)
{
    int c = connect_to(path);
    if (c < 0) return 1;
    uint32_t n = (uint32_t)strlen(text);
    uint8_t buf[512];
    uint32_t op = OP_PING;
    memcpy(buf, &op, 4);
    memcpy(buf + 4, text, n);
    uint32_t total = 4 + n;
    if (write_full(c, &total, 4) != 0 || write_full(c, buf, 4 + n) != 0) return 1;
    uint32_t rop; uint8_t rd[512];
    int r = recv_packet(c, &rop, rd, sizeof rd);
    if (r < (int)n) { fprintf(stderr, "应答异常\n"); return 1; }
    printf("中继应答：%.*s\n", r, rd);
    close(c);
    return 0;
}

static int cmd_reg(const char *path, const char *name)
{
    int c = connect_to(path);
    if (c < 0) return 1;
    uint32_t n = (uint32_t)strlen(name);
    uint32_t total = 4 + 4 + n;
    uint32_t op = OP_REGISTER;
    if (write_full(c, &total, 4) || write_full(c, &op, 4) || write_full(c, &n, 4) || write_full(c, name, n)) return 1;
    uint32_t rop; uint8_t rd[64];
    int r = recv_packet(c, &rop, rd, sizeof rd);
    uint32_t h = 0;
    if (r >= 4) memcpy(&h, rd, 4);
    printf("注册 %s => handle %u\n", name, h);
    close(c);
    return h ? 0 : 1;
}

static int cmd_get(const char *path, const char *name)
{
    int c = connect_to(path);
    if (c < 0) return 1;
    uint32_t n = (uint32_t)strlen(name);
    uint32_t total = 4 + 4 + n;
    uint32_t op = OP_LOOKUP;
    if (write_full(c, &total, 4) || write_full(c, &op, 4) || write_full(c, &n, 4) || write_full(c, name, n)) return 1;
    uint32_t rop; uint8_t rd[64];
    int r = recv_packet(c, &rop, rd, sizeof rd);
    uint32_t h = 0;
    if (r >= 4) memcpy(&h, rd, 4);
    printf("查找 %s => handle %u\n", name, h);
    close(c);
    return h ? 0 : 1;
}

static int cmd_call(const char *path, const char *handle, const char *code, const char *text)
{
    int c = connect_to(path);
    if (c < 0) return 1;
    uint32_t h = (uint32_t)strtoul(handle, NULL, 0);
    uint32_t cd = (uint32_t)strtoul(code, NULL, 0);
    uint32_t dl = (uint32_t)strlen(text);
    uint32_t total = 4 + 12 + dl;
    uint32_t op = OP_TRANSACT;
    if (write_full(c, &total, 4) || write_full(c, &op, 4) || write_full(c, &h, 4) ||
        write_full(c, &cd, 4) || write_full(c, &dl, 4) || write_full(c, text, dl)) return 1;
    uint32_t rop; uint8_t rd[4096];
    int r = recv_packet(c, &rop, rd, sizeof rd);
    if (r < 4) { fprintf(stderr, "无应答\n"); return 1; }
    uint32_t status; memcpy(&status, rd, 4);
    printf("事务应答 status=%u body=%.*s\n", status, r - 8 > 0 ? r - 8 : 0, rd + 8);
    close(c);
    return status == 0 ? 0 : 1;
}

static int send_register(int c, const char *name)
{
    uint32_t n = (uint32_t)strlen(name);
    uint32_t total = 8 + n;
    uint32_t op = OP_REGISTER;
    if (write_full(c, &total, 4) || write_full(c, &op, 4) || write_full(c, &n, 4) || write_full(c, name, n)) return 0;
    uint32_t rop; uint8_t rd[64];
    int r = recv_packet(c, &rop, rd, sizeof rd);
    uint32_t h = 0;
    if (r >= 4) memcpy(&h, rd, 4);
    return (int)h;
}

static int cmd_listen(const char *path, const char *name)
{
    int c = connect_to(path);
    if (c < 0) return 1;
    if (name && *name) {
        int h = send_register(c, name);
        printf("已注册 %s => handle %d\n", name, h);
    }
    printf("服务端待命（收到事务回 OK）\n");
    fflush(stdout);
    for (;;) {
        uint32_t rop; uint8_t rd[4096];
        int r = recv_packet(c, &rop, rd, sizeof rd);
        if (r < 0) break;
        if (rop != OP_INCOMING || r < 12) continue;
        uint32_t code, dl;
        memcpy(&code, rd + 4, 4);
        memcpy(&dl, rd + 8, 4);
        printf("收到事务 code=%u len=%u\n", code, dl);
        fflush(stdout);
        const char *ans = "OK";
        uint32_t alen = 2;
        uint32_t total = 4 + 8 + alen;
        uint32_t op = OP_REPLY;
        if (write_full(c, &total, 4) || write_full(c, &op, 4) || write_full(c, &code, 4) ||
            write_full(c, &alen, 4) || write_full(c, ans, alen)) break;
    }
    close(c);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr,
                "用法: %s serve <sock>\n"
                "      %s ping <sock> [文本]\n"
                "      %s reg <sock> <名字>\n"
                "      %s get <sock> <名字>\n"
                "      %s call <sock> <handle> <code> <文本>\n"
                "      %s listen <sock> [注册名]\n",
                argv[0], argv[0], argv[0], argv[0], argv[0], argv[0]);
        return 2;
    }
    if (!strcmp(argv[1], "serve")) return serve(argv[2]);
    if (!strcmp(argv[1], "ping")) return cmd_ping(argv[2], argc > 3 ? argv[3] : "PING");
    if (!strcmp(argv[1], "reg") && argc >= 4) return cmd_reg(argv[2], argv[3]);
    if (!strcmp(argv[1], "get") && argc >= 4) return cmd_get(argv[2], argv[3]);
    if (!strcmp(argv[1], "call") && argc >= 5) return cmd_call(argv[2], argv[3], argv[4], argc > 5 ? argv[5] : "");
    if (!strcmp(argv[1], "listen")) return cmd_listen(argv[2], argc > 3 ? argv[3] : NULL);
    fprintf(stderr, "参数不对\n");
    return 2;
}