/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * binder_broker —— 容器路线的 Binder 中转
 *
 * 容器里没有 /dev/binder，真实 GSI 的 servicemanager / SurfaceFlinger 都要 binder。
 * 这里的做法：
 *   1) 一个进程内（或跨进程 Unix socket）的「服务表」broker，按名字注册服务函数；
 *   2) 一层 binder ioctl 翻译：把 BINDER_WRITE_READ 里的事务指令解析出来，
 *      按 target.handle 找到服务、就地调用、把返回值编码成 BR_REPLY 塞回读缓冲。
 *
 * 只覆盖容器里真正用得到的子集：BC_TRANSACTION / BC_REPLY / BC_ENTER_LOOPER /
 * BC_FREE_BUFFER / BR_TRANSACTION_COMPLETE / BR_REPLY / BR_NOOP。其余指令透传成 BR_NOOP，
 * 保证调用方不会卡死（宁可拿到空 reply，也不要 hang 在 ioctl 上）。
 *
 * 本文件同时可编译成宿主自检程序（ORTUI_BINDER_SELFTEST）。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <errno.h>
#include <unistd.h>
#include <pthread.h>

#include "binder_broker.h"

/* ---------------- 服务表 ---------------- */
typedef struct {
    char name[64];
    ortui_binder_fn fn;
    void *user;
} svc_entry_t;

static svc_entry_t g_svcs[BINDER_BROKER_MAX_SERVICES];
static int g_svc_count = 0;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

int ortui_binder_register(const char *name, ortui_binder_fn fn, void *user)
{
    if (!name || !fn) return -EINVAL;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < g_svc_count; i++) {
        if (strcmp(g_svcs[i].name, name) == 0) {
            g_svcs[i].fn = fn; g_svcs[i].user = user;
            pthread_mutex_unlock(&g_lock);
            return 0;
        }
    }
    if (g_svc_count >= BINDER_BROKER_MAX_SERVICES) {
        pthread_mutex_unlock(&g_lock);
        return -ENOSPC;
    }
    snprintf(g_svcs[g_svc_count].name, sizeof g_svcs[0].name, "%s", name);
    g_svcs[g_svc_count].fn = fn;
    g_svcs[g_svc_count].user = user;
    g_svc_count++;
    pthread_mutex_unlock(&g_lock);
    return 0;
}

int ortui_binder_unregister(const char *name)
{
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < g_svc_count; i++) {
        if (strcmp(g_svcs[i].name, name) == 0) {
            memmove(&g_svcs[i], &g_svcs[i + 1], sizeof(svc_entry_t) * (size_t)(g_svc_count - i - 1));
            g_svc_count--;
            pthread_mutex_unlock(&g_lock);
            return 0;
        }
    }
    pthread_mutex_unlock(&g_lock);
    return -ENOENT;
}

/* handle 约定：0 = servicemanager，1..N = 注册顺序 + 1 */
static svc_entry_t *find_by_handle(uint32_t handle)
{
    if (handle == 0) return NULL;
    int idx = (int)handle - 1;
    if (idx < 0 || idx >= g_svc_count) return NULL;
    return &g_svcs[idx];
}

int ortui_binder_handle_of(const char *name)
{
    for (int i = 0; i < g_svc_count; i++)
        if (strcmp(g_svcs[i].name, name) == 0) return i + 1;
    return -1;
}


/* ---------------- servicemanager（handle 0）---------------- */
/* Binder Parcel 里字符串是 string16：int32 字符数 + 2*len 字节 UTF-16LE。
   Parcel 数据区最前面 4 字节是 dataSize 自身。 */
static int parcel_read_string16(const uint8_t *d, size_t n, size_t *off,
                                char *out, size_t cap)
{
    if (*off + 4 > n) return -1;
    int32_t len;
    memcpy(&len, d + *off, 4);
    *off += 4;
    if (len < 0) return -1;
    size_t bytes = (size_t)len * 2;
    if (*off + bytes > n) return -1;
    size_t k = 0;
    for (int i = 0; i < len && k + 1 < cap; i++) out[k++] = (char)d[*off + (size_t)i * 2];
    out[k] = 0;
    *off += bytes;
    return 0;
}

static void parcel_write_int32(uint8_t *out, size_t *sz, int32_t v)
{
    uint32_t data_size = 8;
    memcpy(out, &data_size, 4);
    memcpy(out + 4, &v, 4);
    *sz = 8;
}

/* IServiceManager 的事务码（AOSP libbinder：1=getService 2=checkService 3=addService） */
#define SM_GET_SERVICE   1
#define SM_CHECK_SERVICE 2
#define SM_ADD_SERVICE   3

static int32_t sm_dispatch(uint32_t code, const void *in, size_t insz,
                           void *out, size_t *out_size)
{
    const uint8_t *d = (const uint8_t *)in;
    char name[128] = "";
    size_t off = 4;                 /* 跳过 parcel 头 */
    int have_name = (d && insz > 4 && parcel_read_string16(d, insz, &off, name, sizeof name) == 0);

    if (!have_name) {
        parcel_write_int32((uint8_t *)out, out_size, 0);
        return BINDER_STATUS_OK;
    }
    if (code == SM_GET_SERVICE || code == SM_CHECK_SERVICE) {
        int h = ortui_binder_handle_of(name);
        parcel_write_int32((uint8_t *)out, out_size, h > 0 ? h : 0);
        return BINDER_STATUS_OK;
    }
    if (code == SM_ADD_SERVICE) {
        /* 客机进程注册进来的服务：记名字，handle 由表顺序决定 */
        if (ortui_binder_handle_of(name) < 0) {
            pthread_mutex_lock(&g_lock);
            if (g_svc_count < BINDER_BROKER_MAX_SERVICES) {
                snprintf(g_svcs[g_svc_count].name, sizeof g_svcs[0].name, "%s", name);
                g_svcs[g_svc_count].fn = NULL;
                g_svc_count++;
            }
            pthread_mutex_unlock(&g_lock);
        }
        *out_size = 0;
        return BINDER_STATUS_OK;
    }
    *out_size = 0;
    return BINDER_STATUS_OK;
}

/* 直接调用（不走 ioctl），给需要同步结果的内部代码用 */
int32_t ortui_binder_call(uint32_t handle, uint32_t code,
                          const void *in, size_t in_size,
                          void *out, size_t *out_size)
{
    if (handle == 0) return sm_dispatch(code, in, in_size, out, out_size);
    svc_entry_t *s = find_by_handle(handle);
    if (!s) return BINDER_STATUS_BAD_HANDLE;
    if (!s->fn) return BINDER_STATUS_BAD_HANDLE;
    return s->fn(s->user, code, in, in_size, out, out_size);
}

/* ---------------- binder 协议结构（AOSP 对齐） ---------------- */
#define BC_TRANSACTION       0x0040
#define BC_REPLY             0x0041
#define BC_ENTER_LOOPER      0x000c
#define BC_EXIT_LOOPER       0x000d
#define BC_FREE_BUFFER       0x0010
#define BR_TRANSACTION       0x8040
#define BR_REPLY             0x8041
#define BR_TRANSACTION_COMPLETE 0x8036
#define BR_NOOP              0x8028
#define BR_FAILED_REPLY      0x80f1

typedef struct { uint64_t cookie; uint64_t ptr; } binder_uintptr_t_a;

typedef struct {
    binder_uintptr_t_a buffer;        /* 数据区地址 */
    binder_uintptr_t_a offsets;
    uint32_t data_size;
    uint32_t offsets_size;
    uint32_t flags;                   /* 0x7f | TF_ONE_WAY<<16 之类，简化只取低位 */
} binder_transaction_data_t;

typedef struct {
    binder_uintptr_t_a target;        /* 服务端读时是 binder 指针，客户端写时是 handle 值 */
    binder_uintptr_t_a cookie;
    uint32_t code;
    uint32_t flags;
    int32_t sender_pid;
    uint32_t sender_euid;
    binder_transaction_data_t data;
} binder_transaction_data_full_t;

typedef struct {
    uint32_t cmd;
    union {
        binder_transaction_data_full_t txn;
        binder_uintptr_t_a ptr;
        uint32_t u32;
    } u;
} binder_iovec_cmd_t;

typedef struct {
    int32_t read_consumed;
    uint32_t read_size;
    binder_uintptr_t_a read_buffer;
    uint32_t write_consumed;
    uint32_t write_size;
    binder_uintptr_t_a write_buffer;
} binder_write_read_t;

/* ---------------- ioctl 翻译 ---------------- */
/*
 * 返回值：写入 read_buffer 的字节数（>=0），或负 errno。
 * read_buffer 由调用方准备好，里面塞 BR_* 返回指令。
 */
int ortui_binder_translate_write_read(void *bwr_)
{
    binder_write_read_t *bwr = (binder_write_read_t *)bwr_;
    if (!bwr) return -EINVAL;
    uint8_t *wbuf = (uint8_t *)(uintptr_t)bwr->write_buffer.ptr;
    uint8_t *rbuf = (uint8_t *)(uintptr_t)bwr->read_buffer.ptr;
    size_t rcap = bwr->read_size;
    size_t rused = 0;
    size_t off = 0;

    if (wbuf) {
        while (off + sizeof(uint32_t) <= bwr->write_size) {
            binder_iovec_cmd_t *c = (binder_iovec_cmd_t *)(wbuf + off);
            uint32_t cmd = c->cmd;

            if (cmd == BC_ENTER_LOOPER || cmd == BC_EXIT_LOOPER || cmd == BC_FREE_BUFFER) {
                size_t need = (cmd == BC_FREE_BUFFER) ? sizeof(uint32_t) + sizeof(binder_uintptr_t_a)
                                                      : sizeof(uint32_t);
                off += need;
                continue;
            }

            if (cmd == BC_TRANSACTION || cmd == BC_REPLY) {
                binder_transaction_data_full_t *t = &c->u.txn;
                size_t need = sizeof(uint32_t) + sizeof(*t);
                off += need;

                /* 事务完成通知：真实 binder 先回 BR_TRANSACTION_COMPLETE */
                if (rused + sizeof(uint32_t) <= rcap) {
                    uint32_t bcmd = BR_TRANSACTION_COMPLETE;
                    memcpy(rbuf + rused, &bcmd, sizeof bcmd);
                    rused += sizeof bcmd;
                }

                /* 取入参 */
                const void *in = (const void *)(uintptr_t)t->data.buffer.ptr;
                size_t insz = t->data.data_size;
                uint8_t *outbuf = (uint8_t *)calloc(1, 64 * 1024);
                size_t outsz = 64 * 1024;
                int32_t status = BINDER_STATUS_OK;

                if (cmd == BC_TRANSACTION) {
                    status = ortui_binder_call((uint32_t)t->target.ptr, t->code,
                                               in, insz, outbuf, &outsz);
                } else {
                    /* BC_REPLY 在容器里没有对端，直接当成功空回复 */
                    outsz = 0;
                }

                /* 写 BR_REPLY */
                size_t reply_hdr = sizeof(uint32_t) + sizeof(*t);
                if (rused + reply_hdr <= rcap) {
                    uint32_t bcmd = (status == BINDER_STATUS_OK) ? BR_REPLY : BR_FAILED_REPLY;
                    memcpy(rbuf + rused, &bcmd, sizeof bcmd);
                    binder_transaction_data_full_t rt;
                    memset(&rt, 0, sizeof rt);
                    rt.code = status;
                    rt.data.data_size = (uint32_t)(outsz > 64 * 1024 ? 0 : outsz);
                    rt.data.buffer.ptr = (uint64_t)(uintptr_t)outbuf;
                    rt.data.offsets_size = 0;
                    memcpy(rbuf + rused + sizeof bcmd, &rt, sizeof rt);
                    rused += reply_hdr;
                } else {
                    free(outbuf);
                }
                /* 注意：outbuf 的生命周期在真实实现里要挂到 BC_FREE_BUFFER；
                   这里为了自检简单，调用方读完即可，由 ortui_binder_release 释放 */
                continue;
            }

            /* 未知指令：吃掉一个 uint32，回 BR_NOOP */
            off += sizeof(uint32_t);
            if (rused + sizeof(uint32_t) <= rcap) {
                uint32_t bcmd = BR_NOOP;
                memcpy(rbuf + rused, &bcmd, sizeof bcmd);
                rused += sizeof bcmd;
            }
        }
        bwr->write_consumed = (uint32_t)off;
    }
    bwr->read_consumed = (int32_t)rused;
    return (int)rused;
}

/* ---------------- 宿主自检 ---------------- */
#ifdef ORTUI_BINDER_SELFTEST
#include <assert.h>

static int32_t demo_ping(void *user, uint32_t code, const void *in, size_t insz,
                         void *out, size_t *outsz)
{
    (void)user; (void)code; (void)in; (void)insz;
    const char *msg = "pong";
    size_t n = strlen(msg) + 1;
    if (*outsz < n) return BINDER_STATUS_BAD_HANDLE;
    memcpy(out, msg, n);
    *outsz = n;
    return BINDER_STATUS_OK;
}

static int32_t demo_add(void *user, uint32_t code, const void *in, size_t insz,
                        void *out, size_t *outsz)
{
    (void)user; (void)code;
    if (insz < 8) return 1;
    int32_t a, b;
    memcpy(&a, in, 4); memcpy(&b, (const char *)in + 4, 4);
    int32_t s = a + b;
    memcpy(out, &s, 4);
    *outsz = 4;
    return 0;
}

int main(void)
{
    printf("[self] register: %d %d\n",
        ortui_binder_register("demo.ping", demo_ping, NULL),
        ortui_binder_register("demo.add", demo_add, NULL));

    int h_ping = ortui_binder_handle_of("demo.ping");
    int h_add = ortui_binder_handle_of("demo.add");
    printf("[self] handles ping=%d add=%d\n", h_ping, h_add);

    /* 走 ioctl 翻译路径：模拟 libbinder 发出的 BC_TRANSACTION */
    size_t wcap = 4096, rcap = 8192;
    uint8_t *wbuf = calloc(1, wcap);
    uint8_t *rbuf = calloc(1, rcap);

    int32_t operands[2] = { 17, 25 };
    binder_iovec_cmd_t *c = (binder_iovec_cmd_t *)wbuf;
    c->cmd = BC_TRANSACTION;
    c->u.txn.target.ptr = (uint64_t)h_add;
    c->u.txn.code = 1;
    c->u.txn.data.buffer.ptr = (uint64_t)(uintptr_t)operands;
    c->u.txn.data.data_size = sizeof operands;
    size_t wused = sizeof(uint32_t) + sizeof(binder_transaction_data_full_t);

    binder_write_read_t bwr;
    memset(&bwr, 0, sizeof bwr);
    bwr.write_buffer.ptr = (uint64_t)(uintptr_t)wbuf;
    bwr.write_size = (uint32_t)wused;
    bwr.read_buffer.ptr = (uint64_t)(uintptr_t)rbuf;
    bwr.read_size = (uint32_t)rcap;

    int n = ortui_binder_translate_write_read(&bwr);
    printf("[self] translate -> %d bytes (consumed read=%d write=%u)\n", n, bwr.read_consumed, bwr.write_consumed);

    /* 逐条解返回指令 */
    int ok_complete = 0, ok_reply = 0, sum = -1;
    size_t off = 0;
    while (off + 4 <= (size_t)bwr.read_consumed) {
        uint32_t cmd;
        memcpy(&cmd, rbuf + off, 4);
        if (cmd == BR_TRANSACTION_COMPLETE) { ok_complete = 1; off += 4; }
        else if (cmd == BR_REPLY) {
            binder_transaction_data_full_t rt;
            memcpy(&rt, rbuf + off + 4, sizeof rt);
            if (rt.data.data_size == 4) memcpy(&sum, (void *)(uintptr_t)rt.data.buffer.ptr, 4);
            ok_reply = 1;
            off += 4 + sizeof rt;
        } else { printf("[self] unknown cmd 0x%x\n", cmd); break; }
    }
    printf("[self] BR_TRANSACTION_COMPLETE=%d BR_REPLY=%d sum=%d (expect 42)\n", ok_complete, ok_reply, sum);

    int pass = ok_complete && ok_reply && sum == 42;
    printf("[self] %s\n", pass ? "BINDER BROKER PASS" : "BINDER BROKER FAIL");
    return pass ? 0 : 1;
}
#endif