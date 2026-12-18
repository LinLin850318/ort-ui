/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * binder_bus —— guest 之间的 binder 总线（服务端）
 *
 * 为什么要有这个文件：容器里的 guest 打不开真的 /dev/binder（SELinux + 节点权限），
 * 而 servicemanager / SurfaceFlinger / zygote 之间全靠 binder 说话。旧的 binder_proxy
 * 只有一个「一问一答」的模型：客户端发 BC_TRANSACTION 后，事务被推给服务端，
 * 服务端回 BC_REPLY，但**没人把应答送回客户端那个连接**——它按 last_handle 猜接收方，
 * 并发一来就错，而且客户端线程根本不知道要等谁。结果是 SF 和 zygote 都卡在 looper 里。
 *
 * 这里改成带事务号的总线：
 *   - 每条事务在总线分配一个 seq
 *   - 服务端回 REPLY 时带同一个 seq，总线据此把结果送回**发起它的那条连接**
 *   - oneway(flags & 1) 立即回空结果，不等回复
 *   - 服务端断开时，把它欠着的所有事务一次性失败掉，客户端不会永久挂住
 *
 * 帧格式：u32 长度 | u8 类型 | 负载（长度含类型与负载，不含长度自身）
 *
 * 用法：
 *   binder_bus serve <socket>          起总线（容器启动时拉起）
 *   binder_bus selftest                起总线 + fork 两个 guest 跑完整闭环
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
#include <sys/wait.h>
#include <poll.h>
#include <signal.h>

#define T_HELLO    1
#define T_WELCOME  2
#define T_REGISTER 3
#define T_ACK      4
#define T_LOOKUP   5
#define T_TRANSACT 6
#define T_REPLY    7
#define T_INCOMING 8
#define T_RESULT   9
#define T_DEATH    10

#define TF_ONE_WAY 0x01
#define MAX_CONN   64
#define MAX_NAME   128
#define MAX_OBJ    128
#define MAX_PENDING 512
#define MAX_FRAME  (1u << 20)

struct obj { char name[MAX_NAME]; uint32_t handle; int owner; };
struct pending { uint64_t seq; int caller; uint32_t target; int used; };

struct conn { int fd; int alive; uint32_t pid; };

static struct obj g_obj[MAX_OBJ];
static int g_nobj;
static uint32_t g_next_handle = 1;
static struct pending g_pending[MAX_PENDING];
static uint64_t g_next_seq = 1;

static int wfull(int fd, const void *b, size_t n)
{
    size_t o = 0;
    while (o < n) {
        ssize_t w = write(fd, (const char *)b + o, n - o);
        if (w <= 0) return -1;
        o += (size_t)w;
    }
    return 0;
}

static int rfull(int fd, void *b, size_t n)
{
    size_t o = 0;
    while (o < n) {
        ssize_t r = read(fd, (char *)b + o, n - o);
        if (r <= 0) return -1;
        o += (size_t)r;
    }
    return 0;
}

static int send_frame(int fd, uint8_t type, const void *payload, uint32_t n)
{
    uint32_t len = 1 + n;
    uint8_t head[5];
    memcpy(head, &len, 4);
    head[4] = type;
    if (wfull(fd, head, 5) != 0) return -1;
    if (n) return wfull(fd, payload, n);
    return 0;
}

static int find_obj(const char *name)
{
    for (int i = 0; i < g_nobj; i++) if (!strcmp(g_obj[i].name, name)) return i;
    return -1;
}

static int find_handle(uint32_t h)
{
    for (int i = 0; i < g_nobj; i++) if (g_obj[i].handle == h) return i;
    return -1;
}

static struct pending *pending_add(uint64_t *seq_out, int caller, uint32_t target)
{
    for (int i = 0; i < MAX_PENDING; i++) {
        if (!g_pending[i].used) {
            g_pending[i].used = 1;
            g_pending[i].seq = g_next_seq++;
            g_pending[i].caller = caller;
            g_pending[i].target = target;
            *seq_out = g_pending[i].seq;
            return &g_pending[i];
        }
    }
    return NULL;
}

static struct pending *pending_take(uint64_t seq, int owner)
{
    for (int i = 0; i < MAX_PENDING; i++) {
        if (g_pending[i].used && g_pending[i].seq == seq) {
            /* owner 过滤：只有服务端本人能回这个 seq，别人猜不到也不该能回 */
            if (owner >= 0 && g_pending[i].caller != owner) {
                int e = find_handle(g_pending[i].target);
                if (e < 0 || g_obj[e].owner != owner) return NULL;
            }
            g_pending[i].used = 0;
            return &g_pending[i];
        }
    }
    return NULL;
}

/* 服务端没了：把它欠的所有事务都失败掉，客户端才不会挂在等 REPL 上 */
static void fail_pending_of(struct conn *cs, int n, int owner_idx)
{
    for (int i = 0; i < MAX_PENDING; i++) {
        if (!g_pending[i].used) continue;
        if (g_pending[i].caller == owner_idx) { g_pending[i].used = 0; continue; }
        int e = find_handle(g_pending[i].target);
        if (e < 0 || g_obj[e].owner != owner_idx) continue;
        int caller = g_pending[i].caller;
        uint64_t seq = g_pending[i].seq;
        g_pending[i].used = 0;
        if (caller >= 0 && caller < n && cs[caller].alive) {
            uint8_t body[16];
            uint32_t status = 0xffffffffu;
            uint32_t zero = 0;
            memcpy(body, &seq, 8);
            memcpy(body + 8, &status, 4);
            memcpy(body + 12, &zero, 4);
            send_frame(cs[caller].fd, T_RESULT, body, sizeof body);
        }
    }
}

static void handle(struct conn *cs, int idx, int n, const uint8_t *buf, uint32_t len)
{
    if (len < 1) return;
    uint8_t type = buf[0];
    const uint8_t *p = buf + 1;
    uint32_t rest = len - 1;

    switch (type) {
    case T_HELLO: {
        if (rest >= 4) memcpy(&cs[idx].pid, p, 4);
        uint8_t body[8];
        uint32_t id = (uint32_t)idx;
        memcpy(body, &id, 4);
        memcpy(body + 4, &g_next_handle, 4);
        send_frame(cs[idx].fd, T_WELCOME, body, 8);
        break;
    }
    case T_REGISTER: {
        uint32_t h = 0;
        if (rest >= 2) {
            uint16_t nl; memcpy(&nl, p, 2);
            if (nl > 0 && nl < MAX_NAME && rest >= 2u + nl) {
                char name[MAX_NAME];
                memcpy(name, p + 2, nl);
                name[nl] = 0;
                int e = find_obj(name);
                if (e >= 0) {
                    if (g_obj[e].owner == idx) h = g_obj[e].handle;
                    else h = 0;   /* 别人占着这个名字，拒绝冒名 */
                } else if (g_nobj < MAX_OBJ) {
                    h = g_next_handle++;
                    strncpy(g_obj[g_nobj].name, name, MAX_NAME - 1);
                    g_obj[g_nobj].name[MAX_NAME - 1] = 0;
                    g_obj[g_nobj].handle = h;
                    g_obj[g_nobj].owner = idx;
                    g_nobj++;
                }
            }
        }
        send_frame(cs[idx].fd, T_ACK, &h, 4);
        break;
    }
    case T_LOOKUP: {
        uint32_t h = 0;
        if (rest >= 2) {
            uint16_t nl; memcpy(&nl, p, 2);
            if (nl > 0 && nl < MAX_NAME && rest >= 2u + nl) {
                char name[MAX_NAME];
                memcpy(name, p + 2, nl);
                name[nl] = 0;
                int e = find_obj(name);
                if (e >= 0) h = g_obj[e].handle;
            }
        }
        send_frame(cs[idx].fd, T_ACK, &h, 4);
        break;
    }
    case T_TRANSACT: {
        /* seq 由总线分配，客户端传来的值不用 */
        if (rest < 20) break;
        uint32_t target, code, flags, dlen;
        memcpy(&target, p + 8, 4);
        memcpy(&code, p + 12, 4);
        memcpy(&flags, p + 16, 4);
        memcpy(&dlen, p + 20, 4);
        if (rest < 24 || dlen > rest - 24) {
            /* 帧不自洽：直接失败，别让客户端等 */
            uint64_t seq = 0;
            struct pending *pd = pending_add(&seq, idx, target);
            (void)pd;
            uint8_t body[16];
            uint32_t status = 0xfffffffeu, zero = 0;
            memcpy(body, &seq, 8);
            memcpy(body + 8, &status, 4);
            memcpy(body + 12, &zero, 4);
            send_frame(cs[idx].fd, T_RESULT, body, sizeof body);
            break;
        }
        int e = find_handle(target);
        uint64_t seq = 0;
        struct pending *pd = pending_add(&seq, idx, target);
        if (!pd) {
            uint8_t body[16];
            uint32_t status = 0xfffffffeu, zero = 0;
            memcpy(body, &seq, 8);
            memcpy(body + 8, &status, 4);
            memcpy(body + 12, &zero, 4);
            send_frame(cs[idx].fd, T_RESULT, body, sizeof body);
            break;
        }
        if (e < 0 || !cs[g_obj[e].owner].alive) {
            pd->used = 0;
            uint8_t body[16];
            uint32_t status = 0xffffffffu, zero = 0;
            memcpy(body, &seq, 8);
            memcpy(body + 8, &status, 4);
            memcpy(body + 12, &zero, 4);
            send_frame(cs[idx].fd, T_RESULT, body, sizeof body);
            break;
        }
        /* 推给服务端：seq | code | flags | dlen | data */
        uint32_t bodylen = 8 + 4 + 4 + 4 + dlen;
        uint8_t *body = malloc(bodylen);
        if (!body) { pd->used = 0; break; }
        memcpy(body, &seq, 8);
        memcpy(body + 8, &code, 4);
        memcpy(body + 12, &flags, 4);
        memcpy(body + 16, &dlen, 4);
        if (dlen) memcpy(body + 20, p + 24, dlen);
        int owner = g_obj[e].owner;
        send_frame(cs[owner].fd, T_INCOMING, body, bodylen);
        free(body);
        if (flags & TF_ONE_WAY) {
            pd->used = 0;
            uint8_t rb[16];
            uint32_t status = 0, zero = 0;
            memcpy(rb, &seq, 8);
            memcpy(rb + 8, &status, 4);
            memcpy(rb + 12, &zero, 4);
            send_frame(cs[idx].fd, T_RESULT, rb, sizeof rb);
        }
        break;
    }
    case T_REPLY: {
        if (rest < 20) break;
        uint64_t seq;
        uint32_t code, flags, dlen;
        memcpy(&seq, p, 8);
        memcpy(&code, p + 8, 4);
        memcpy(&flags, p + 12, 4);
        memcpy(&dlen, p + 16, 4);
        if (dlen > rest - 20) dlen = rest - 20;
        struct pending *pd = pending_take(seq, idx);
        if (!pd) break;
        int caller = pd->caller;
        if (caller < 0 || caller >= n || !cs[caller].alive) break;
        uint32_t bodylen = 8 + 4 + 4;
        uint8_t *body = malloc(bodylen + dlen);
        if (!body) break;
        uint32_t status = 0;
        memcpy(body, &seq, 8);
        memcpy(body + 8, &status, 4);
        memcpy(body + 12, &dlen, 4);
        if (dlen) memcpy(body + 16, p + 20, dlen);
        send_frame(cs[caller].fd, T_RESULT, body, bodylen + dlen);
        free(body);
        break;
    }
    default:
        break;
    }
}

/* 连接断了：把它注册过的名字全部摘掉。
 * 以前不摘，同一个服务名重启一次就永远注册不上（REGISTER 看到 old owner 还在，
 * 判定冒名直接回 0），表现是「服务端起来就退出」。 */
static void drop_objects_of(int owner_idx)
{
    int w = 0;
    for (int i = 0; i < g_nobj; i++) {
        if (g_obj[i].owner == owner_idx) continue;
        if (w != i) g_obj[w] = g_obj[i];
        w++;
    }
    g_nobj = w;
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
    if (listen(srv, 32) != 0) { perror("listen"); return 1; }
    printf("binder bus 就绪：%s\n", path);
    fflush(stdout);

    struct conn cs[MAX_CONN];
    int n = 0;
    memset(cs, 0, sizeof cs);

    for (;;) {
        struct pollfd pf[MAX_CONN + 1];
        memset(pf, 0, sizeof pf);
        pf[0].fd = srv; pf[0].events = POLLIN;
        int live = 0;
        for (int i = 0; i < n; i++) {
            if (!cs[i].alive) continue;
            pf[i + 1].fd = cs[i].fd;
            pf[i + 1].events = POLLIN;
            live++;
        }
        if (poll(pf, (nfds_t)n + 1, 1000) < 0) { if (errno == EINTR) continue; break; }

        if (pf[0].revents & POLLIN) {
            int c = accept(srv, NULL, NULL);
            if (c >= 0) {
                if (n < MAX_CONN) {
                    memset(&cs[n], 0, sizeof cs[n]);
                    cs[n].fd = c; cs[n].alive = 1;
                    n++;
                } else close(c);
            }
            continue;
        }
        for (int i = 0; i < n; i++) {
            if (!cs[i].alive) continue;
            if (!(pf[i + 1].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            uint32_t len;
            if (rfull(cs[i].fd, &len, 4) != 0 || len == 0 || len > MAX_FRAME) {
                cs[i].alive = 0;
                close(cs[i].fd);
                fail_pending_of(cs, n, i);
                drop_objects_of(i);
                continue;
            }
            uint8_t *buf = malloc(len);
            if (!buf || rfull(cs[i].fd, buf, len) != 0) {
                free(buf);
                cs[i].alive = 0;
                close(cs[i].fd);
                fail_pending_of(cs, n, i);
                drop_objects_of(i);
                continue;
            }
            handle(cs, i, n, buf, len);
            free(buf);
        }
    }
    return 0;
}

/* ---------------- 自检：一条总线 + 两个 guest 进程 ---------------- */

static int client_connect(const char *path)
{
    int c = socket(AF_UNIX, SOCK_STREAM, 0);
    if (c < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    if (connect(c, (struct sockaddr *)&a, sizeof a) != 0) { close(c); return -1; }
    return c;
}

static int selftest(void)
{
    const char *path = "/tmp/ortui-bus-test.sock";
    unlink(path);
    pid_t bus = fork();
    if (bus == 0) { serve(path); _exit(0); }
    usleep(200000);

    pid_t svc = fork();
    if (svc == 0) {
        int c = client_connect(path);
        if (c < 0) _exit(1);
        uint8_t hello[4]; memset(hello, 0, 4);
        send_frame(c, T_HELLO, hello, 4);
        uint32_t len; if (rfull(c, &len, 4) != 0) _exit(1);
        uint8_t *w = malloc(len); if (rfull(c, w, len) != 0) _exit(1); free(w);
        const char *name = "demo.svc";
        uint16_t nl = (uint16_t)strlen(name);
        uint8_t reg[200];
        memcpy(reg, &nl, 2); memcpy(reg + 2, name, nl);
        send_frame(c, T_REGISTER, reg, 2 + nl);
        uint8_t ack[8]; if (rfull(c, &len, 4) != 0) _exit(1);
        uint8_t *ab = malloc(len); if (rfull(c, ab, len) != 0) _exit(1);
        uint32_t h = 0; memcpy(&h, ab + 1, 4); free(ab);
        printf("[服务端] 注册 demo.svc handle=%u\n", h); fflush(stdout);
        /* 等 INCOMING，回 42 */
        for (;;) {
            if (rfull(c, &len, 4) != 0) break;
            uint8_t *f = malloc(len); if (rfull(c, f, len) != 0) break;
            if (f[0] == T_INCOMING && len >= 21) {
                uint64_t seq; memcpy(&seq, f + 1, 8);
                uint32_t dlen; memcpy(&dlen, f + 17, 4);
                printf("[服务端] 收到事务 seq=%llu code=%u len=%u\n",
                       (unsigned long long)seq, *(uint32_t *)(f + 9), dlen);
                fflush(stdout);
                uint8_t rep[32];
                memcpy(rep, &seq, 8);
                uint32_t code = *(uint32_t *)(f + 9), flags = 0, rl = 4;
                int32_t answer = 42;
                memcpy(rep + 8, &code, 4);
                memcpy(rep + 12, &flags, 4);
                memcpy(rep + 16, &rl, 4);
                memcpy(rep + 20, &answer, 4);
                send_frame(c, T_REPLY, rep, 24);
            }
            free(f);
        }
        _exit(0);
    }
    usleep(300000);

    int c = client_connect(path);
    if (c < 0) { fprintf(stderr, "自检：连不上总线\n"); kill(svc, 9); kill(bus, 9); return 1; }
    uint8_t hello[4]; memset(hello, 0, 4);
    send_frame(c, T_HELLO, hello, 4);
    uint32_t len;
    if (rfull(c, &len, 4) != 0) return 1;
    uint8_t *w = malloc(len); if (rfull(c, w, len) != 0) return 1; free(w);

    const char *name = "demo.svc";
    uint16_t nl = (uint16_t)strlen(name);
    uint8_t lk[200]; memcpy(lk, &nl, 2); memcpy(lk + 2, name, nl);
    send_frame(c, T_LOOKUP, lk, 2 + nl);
    if (rfull(c, &len, 4) != 0) return 1;
    uint8_t *lb = malloc(len); if (rfull(c, lb, len) != 0) return 1;
    uint32_t h = 0; memcpy(&h, lb + 1, 4); free(lb);
    if (!h) { fprintf(stderr, "自检：查不到服务\n"); kill(svc, 9); kill(bus, 9); return 1; }

    uint8_t txn[64];
    uint64_t zero = 0;
    memcpy(txn, &zero, 8);
    memcpy(txn + 8, &h, 4);
    uint32_t code = 7, flags = 0, dl = 0;
    memcpy(txn + 12, &code, 4);
    memcpy(txn + 16, &flags, 4);
    memcpy(txn + 20, &dl, 4);
    send_frame(c, T_TRANSACT, txn, 24);

    if (rfull(c, &len, 4) != 0) return 1;
    uint8_t *rb = malloc(len); if (rfull(c, rb, len) != 0) return 1;
    int ok = 0;
    if (rb[0] == T_RESULT && len >= 17) {
        uint32_t status, rl;
        memcpy(&status, rb + 9, 4);
        memcpy(&rl, rb + 13, 4);
        int32_t val = 0;
        if (rl >= 4) memcpy(&val, rb + 17, 4);
        printf("[客户端] status=%u 应答=%d\n", status, val);
        ok = (status == 0 && val == 42);
    } else {
        printf("[客户端] 收到意外帧 type=%u len=%u\n", rb[0], len);
    }
    free(rb);
    close(c);
    kill(svc, 9);
    kill(bus, 9);
    waitpid(svc, NULL, 0);
    waitpid(bus, NULL, 0);
    printf(ok ? "SELFTEST OK\n" : "SELFTEST FAILED\n");
    return ok ? 0 : 1;
}

int main(int argc, char **argv)
{
    if (argc >= 3 && !strcmp(argv[1], "serve")) return serve(argv[2]);
    if (argc >= 2 && !strcmp(argv[1], "selftest")) return selftest();
    fprintf(stderr, "用法: %s serve <socket> | %s selftest\n", argv[0], argv[0]);
    return 2;
}