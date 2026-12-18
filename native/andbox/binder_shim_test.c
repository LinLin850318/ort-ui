/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * binder_shim_test —— 真机前在宿主上把 binder 的「服务端 + 客户端」两侧跑通
 *
 * 走的是 guest 真正会走的路：open("/dev/binder") 拿假 fd，ioctl(BINDER_WRITE_READ)
 * 发 BC_ENTER_LOOPER / BC_TRANSACTION / BC_REPLY。断言的是：
 *   1) server 能通过 addService(handle 0, code 3) 注册自己
 *   2) client 能通过 getService(handle 0, code 1) 拿到 handle
 *   3) client 发事务，server 在 looper 里收到，回 BC_REPLY，client 收到 42
 *
 * 用法：binder_shim_test server <名字> | binder_shim_test client <名字>
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/ioctl.h>

#define BC_TRANSACTION     0x6300
#define BC_REPLY           0x6301
#define BC_FREE_BUFFER     0x6303
#define BC_ENTER_LOOPER    0x630c
#define BR_TRANSACTION     0x7202
#define BR_REPLY           0x7204
#define BR_TRANSACTION_COMPLETE 0x7206

#define BINDER_WRITE_READ  0xc0306201UL
#define BINDER_VERSION     0xc0046209UL

typedef struct { uint64_t ptr; } bptr;
typedef struct {
    union { uint32_t handle; uint64_t ptr; } target;
    uint64_t cookie;
    uint32_t code;
    uint32_t flags;
    int32_t sender_pid;
    uint32_t sender_euid;
    uint64_t data_size;
    uint64_t offsets_size;
    union { struct { bptr buffer; bptr offsets; } ptr; uint8_t buf[16]; } data;
} btxn;
typedef struct {
    int32_t write_size;
    int32_t write_consumed;
    uint64_t write_buffer;
    int32_t read_size;
    int32_t read_consumed;
    uint64_t read_buffer;
} bwtr;

#define CMD_BUF 8192
static uint8_t g_wbuf[CMD_BUF];
static uint8_t g_rbuf[CMD_BUF];

static int g_fd = -1;

static int do_wr(int32_t wsize, int32_t rcap)
{
    bwtr b;
    memset(&b, 0, sizeof b);
    b.write_size = wsize;
    b.write_buffer = (uint64_t)(uintptr_t)g_wbuf;
    b.read_size = rcap;
    b.read_buffer = (uint64_t)(uintptr_t)g_rbuf;
    int rc = ioctl(g_fd, BINDER_WRITE_READ, &b);
    if (rc != 0) return -1;
    return b.read_consumed;
}

/* 把 flat_binder_object 里的 handle 拼进 parcel（getService 的应答就长这样） */
static void put_string16(uint8_t *out, uint32_t *sz, const char *s)
{
    int32_t len = s ? (int32_t)strlen(s) : 0;
    memcpy(out + *sz, &len, 4); *sz += 4;
    for (int i = 0; i < len; i++) {
        uint16_t c = (uint16_t)(unsigned char)s[i];
        memcpy(out + *sz + (size_t)i * 2, &c, 2);
    }
    *sz += (uint32_t)len * 2;
    if ((len & 1) == 0) {
        uint16_t zero = 0;   /* 对齐：奇数长度才补，这里沿用 AOSP 的 (len+1)*2 规则 */
        memcpy(out + *sz, &zero, 2); *sz += 2;
    }
}

static uint32_t server_add_service(const char *name)
{
    uint8_t parcel[512];
    uint32_t sz = 0;
    put_string16(parcel, &sz, name);
    uint32_t type = 0x73626962u, flags = 0x7f | 0x100;
    uint64_t binder = 0, cookie = 0, handle_placeholder = 0;
    memcpy(parcel + sz, &type, 4); sz += 4;
    memcpy(parcel + sz, &flags, 4); sz += 4;
    memcpy(parcel + sz, &binder, 8); sz += 8;
    memcpy(parcel + sz, &cookie, 8); sz += 8;
    memcpy(parcel + sz, &handle_placeholder, 4); sz += 4;
    int32_t allow = 0, dump = 0;
    memcpy(parcel + sz, &allow, 4); sz += 4;
    memcpy(parcel + sz, &dump, 4); sz += 4;

    uint8_t *w = g_wbuf;
    uint32_t cmd = BC_TRANSACTION;
    memcpy(w, &cmd, 4);
    btxn t;
    memset(&t, 0, sizeof t);
    t.target.handle = 0;
    t.code = 3;
    t.data_size = sz;
    t.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)parcel;
    memcpy(w + 4, &t, sizeof t);
    int rc = do_wr(4 + (int32_t)sizeof t, CMD_BUF);
    if (rc < 4) { fprintf(stderr, "addService 无应答\n"); return 0; }
    uint32_t rcmd;
    memcpy(&rcmd, g_rbuf, 4);
    if (rcmd != BR_TRANSACTION_COMPLETE) return 0;
    int32_t status = -1;
    /* 缓冲是 [COMPLETE][BR_REPLY][btxn]：btxn 从第 8 字节开始，
     * 少跳过命令字就会把一个乱值当成 buffer 指针去 free。 */
    if ((uint32_t)rc >= 8 + (int32_t)sizeof(btxn)) {
        btxn rt;
        memcpy(&rt, g_rbuf + 8, sizeof rt);
        if (rt.data_size >= 4 && rt.data.ptr.buffer.ptr) {
            memcpy(&status, (const void *)(uintptr_t)rt.data.ptr.buffer.ptr, 4);
        }
        if (rt.data.ptr.buffer.ptr) {
            uint64_t p = rt.data.ptr.buffer.ptr;
            uint32_t c = BC_FREE_BUFFER;
            memcpy(g_wbuf, &c, 4);
            memcpy(g_wbuf + 4, &p, 8);
            do_wr(12, 0);
        }
    }
    printf("[server] addService status=%d\n", status);
    return status == 0;
}

static uint32_t client_get_service(const char *name)
{
    uint8_t parcel[512];
    uint32_t sz = 0;
    put_string16(parcel, &sz, name);

    uint32_t cmd = BC_TRANSACTION;
    memcpy(g_wbuf, &cmd, 4);
    btxn t;
    memset(&t, 0, sizeof t);
    t.target.handle = 0;
    t.code = 1;
    t.data_size = sz;
    t.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)parcel;
    memcpy(g_wbuf + 4, &t, sizeof t);
    int rc = do_wr(4 + (int32_t)sizeof t, CMD_BUF);
    fprintf(stderr, "[dbg] getService rc=%d\n", rc); fflush(stderr);
    if (rc < (int)(4 + sizeof(btxn))) { fprintf(stderr, "getService 无应答\n"); return 0; }

    uint32_t off = 0;
    uint32_t rcmd;
    memcpy(&rcmd, g_rbuf, 4);
    if (rcmd != BR_TRANSACTION_COMPLETE) return 0;
    off = 4;
    memcpy(&rcmd, g_rbuf + off, 4);
    if (rcmd != BR_REPLY) { fprintf(stderr, "[dbg] 第二条命令是 0x%x\n", rcmd); return 0; }
    off += 4;
    btxn rt;
    memcpy(&rt, g_rbuf + off, sizeof rt);
    off += sizeof rt;
    fprintf(stderr, "[dbg] reply size=%llu ptr=%llx\n", (unsigned long long)rt.data_size, (unsigned long long)rt.data.ptr.buffer.ptr); fflush(stderr);
    int32_t status = -1;
    uint32_t handle = 0;
    if (rt.data_size >= 4) {
        const uint8_t *p = (const uint8_t *)(uintptr_t)rt.data.ptr.buffer.ptr;
        memcpy(&status, p, 4);
        /* status(4) + type(4) + flags(4) + binder(8) + cookie(8) + handle(4) */
        if (rt.data_size >= 32) memcpy(&handle, p + 28, 4);
        fprintf(stderr, "[dbg] parsed status=%d handle=%u\n", status, handle); fflush(stderr);
    }
    if (rt.data.ptr.buffer.ptr) {
        uint64_t ptr = rt.data.ptr.buffer.ptr;
        uint32_t c = BC_FREE_BUFFER;
        memcpy(g_wbuf, &c, 4);
        memcpy(g_wbuf + 4, &ptr, 8);
        do_wr(12, 0);
    }
    printf("[client] getService status=%d handle=%u\n", status, handle);
    return status == 0 ? handle : 0;
}

static int run_server(const char *name)
{
    g_fd = open("/dev/binder", O_RDWR);
    if (g_fd < 0) { perror("open binder"); return 1; }
    int32_t ver = 0;
    ioctl(g_fd, BINDER_VERSION, &ver);
    printf("[server] binder 版本=%d\n", ver);

    if (!server_add_service(name)) return 1;

    /* 进入 looper：写 BC_ENTER_LOOPER，然后反复 ioctl 等事务 */
    uint32_t cmd = BC_ENTER_LOOPER;
    memcpy(g_wbuf, &cmd, 4);
    if (do_wr(4, 0) < 0) return 1;
    printf("[server] 已进入 looper，等待事务…\n"); fflush(stdout);

    for (int round = 0; round < 120; round++) {   /* 等到客户端来为止，别先退出 */
        int rc = do_wr(0, CMD_BUF);
        if (rc <= 0) continue;
        uint32_t off = 0;
        while (off + 4 <= (uint32_t)rc) {
            uint32_t rcmd;
            memcpy(&rcmd, g_rbuf + off, 4);
            off += 4;
            if (rcmd != BR_TRANSACTION) continue;
            if (off + sizeof(btxn) > (uint32_t)rc) break;
            btxn t;
            memcpy(&t, g_rbuf + off, sizeof t);
            off += sizeof t;
            printf("[server] 收到事务 code=%u size=%llu\n", t.code, (unsigned long long)t.data_size);
            fflush(stdout);

            int32_t answer = 42;
            uint32_t rcmd2 = BC_REPLY;
            memcpy(g_wbuf, &rcmd2, 4);
            btxn rt;
            memset(&rt, 0, sizeof rt);
            rt.code = t.code;
            rt.data_size = 4;
            rt.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)&answer;
            memcpy(g_wbuf + 4, &rt, sizeof rt);
            do_wr(4 + (int32_t)sizeof rt, 0);
            if (t.data.ptr.buffer.ptr) {
                uint64_t p = t.data.ptr.buffer.ptr;
                uint32_t c = BC_FREE_BUFFER;
                memcpy(g_wbuf, &c, 4);
                memcpy(g_wbuf + 4, &p, 8);
                do_wr(12, 0);
            }
            printf("[server] 已回复 42\n"); fflush(stdout);
            return 0;   /* 一次就够验证闭环 */
        }
    }
    return 1;
}

static int run_client(const char *name)
{
    g_fd = open("/dev/binder", O_RDWR);
    if (g_fd < 0) { perror("open binder"); return 1; }
    uint32_t h = client_get_service(name);
    if (!h) { fprintf(stderr, "[client] 拿不到服务\n"); return 1; }

    uint8_t payload[8] = { 1, 2, 3, 4, 5, 6, 7, 8 };
    uint32_t cmd = BC_TRANSACTION;
    memcpy(g_wbuf, &cmd, 4);
    btxn t;
    memset(&t, 0, sizeof t);
    t.target.handle = h;
    t.code = 7;
    t.data_size = sizeof payload;
    t.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)payload;
    memcpy(g_wbuf + 4, &t, sizeof t);
    int rc = do_wr(4 + (int32_t)sizeof t, CMD_BUF);
    if (rc <= 0) { fprintf(stderr, "[client] 事务无应答\n"); return 1; }

    uint32_t off = 0;
    int32_t value = -1;
    uint32_t saw_complete = 0, saw_reply = 0;
    while (off + 4 <= (uint32_t)rc) {
        uint32_t rcmd;
        memcpy(&rcmd, g_rbuf + off, 4);
        off += 4;
        if (rcmd == BR_TRANSACTION_COMPLETE) { saw_complete = 1; continue; }
        if (rcmd == BR_REPLY && off + sizeof(btxn) <= (uint32_t)rc) {
            btxn rt;
            memcpy(&rt, g_rbuf + off, sizeof rt);
            off += sizeof rt;
            if (rt.data_size >= 4 && rt.data.ptr.buffer.ptr) {
                memcpy(&value, (const void *)(uintptr_t)rt.data.ptr.buffer.ptr, 4);
            }
            if (rt.data.ptr.buffer.ptr) {
                uint64_t p = rt.data.ptr.buffer.ptr;
                uint32_t c = BC_FREE_BUFFER;
                memcpy(g_wbuf, &c, 4);
                memcpy(g_wbuf + 4, &p, 8);
                do_wr(12, 0);
            }
            saw_reply = 1;
        }
    }
    printf("[client] complete=%u reply=%u 值=%d\n", saw_complete, saw_reply, value);
    if (saw_complete && saw_reply && value == 42) {
        printf("SHIM OK\n");
        return 0;
    }
    printf("SHIM FAILED\n");
    return 1;
}

int main(int argc, char **argv)
{
    if (argc < 3) { fprintf(stderr, "用法: %s server|client <服务名>\n", argv[0]); return 2; }
    if (!strcmp(argv[1], "server")) return run_server(argv[2]);
    if (!strcmp(argv[1], "client")) return run_client(argv[2]);
    return 2;
}