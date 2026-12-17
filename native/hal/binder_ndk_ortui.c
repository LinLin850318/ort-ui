/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * binder_ndk_ortui.c —— 客机侧 NDK binder 兼容层 libbinder_ndk.so
 * （对标 AndVM 的 binder_ndk_compat）
 *
 * 容器里没有 /dev/binder，真实 NDK 应用用的 AIBinder_* / AServiceManager_* 没有实现。
 * 这里把最小可用子集接到自研 binder broker（ortui_binder_register/call）：
 *
 *   AServiceManager_getService / _waitForService
 *   AIBinder_prepareTransaction / AIBinder_transact / AIBinder_incStrong / _decStrong / _delete
 *   AParcel_create / _delete / _writeInt32 / _writeUint32 / _writeInt64 / _writeString
 *   AParcel_readInt32 / _readUint32 / _readInt64 / _readString
 *
 * 负载布局就是裸小端字节，和 binder_broker 的 in/out 约定一致；字符串是
 * [i32 长度含结尾 0][字节][0]。
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef int32_t binder_status_t;
typedef uint32_t transaction_code_t;
#define STATUS_OK 0
#define STATUS_UNKNOWN_ERROR (-1)
#define STATUS_BAD_VALUE (-22)
#define STATUS_NAME_NOT_FOUND (-2)
#define STATUS_FAILED_TRANSACTION (-3)

typedef struct AIBinder {
    char *name;
    int32_t handle;
    int32_t strong;
} AIBinder;

typedef struct AParcel {
    uint8_t *data;
    size_t size, cap, pos;
} AParcel;

static int32_t (*g_call)(uint32_t, uint32_t, const void *, size_t, void *, size_t *);
static int32_t (*g_handle_of)(const char *);

static int ndk_init(void)
{
    if (g_call && g_handle_of) return 0;
    g_call = dlsym(RTLD_DEFAULT, "ortui_binder_call");
    g_handle_of = dlsym(RTLD_DEFAULT, "ortui_binder_handle_of");
    if (g_call && g_handle_of) return 0;
    void *b = dlopen("libbinder_broker.so", RTLD_NOW | RTLD_GLOBAL);
    if (!b) return -1;
    g_call = dlsym(b, "ortui_binder_call");
    g_handle_of = dlsym(b, "ortui_binder_handle_of");
    return (g_call && g_handle_of) ? 0 : -1;
}

static AIBinder *make_binder(const char *instance)
{
    if (!instance || ndk_init() != 0) return NULL;
    int32_t h = g_handle_of(instance);
    if (h <= 0) return NULL;
    AIBinder *b = calloc(1, sizeof *b);
    if (!b) return NULL;
    b->name = strdup(instance);
    b->handle = h;
    b->strong = 1;
    return b;
}

AIBinder *AServiceManager_getService(const char *instance) { return make_binder(instance); }

AIBinder *AServiceManager_waitForService(const char *instance)
{
    /* 容器里服务表是进程内注册的，不存在「稍后才注册」的异步等待，直接查表 */
    return make_binder(instance);
}

void AIBinder_incStrong(AIBinder *b) { if (b) b->strong++; }

void AIBinder_decStrong(AIBinder *b)
{
    if (!b) return;
    if (--b->strong <= 0) { free(b->name); free(b); }
}

void AIBinder_delete(AIBinder *b) { if (b) { free(b->name); free(b); } }

AParcel *AParcel_create(void)
{
    AParcel *p = calloc(1, sizeof *p);
    if (!p) return NULL;
    p->cap = 256;
    p->data = malloc(p->cap);
    if (!p->data) { free(p); return NULL; }
    return p;
}

void AParcel_delete(AParcel *p)
{
    if (!p) return;
    free(p->data);
    free(p);
}

static int p_ensure(AParcel *p, size_t extra)
{
    if (p->size + extra <= p->cap) return 0;
    size_t nc = p->cap ? p->cap : 256;
    while (nc < p->size + extra) nc *= 2;
    uint8_t *nd = realloc(p->data, nc);
    if (!nd) return -1;
    p->data = nd; p->cap = nc;
    return 0;
}

static int p_put(AParcel *p, const void *v, size_t n)
{
    if (!p || p_ensure(p, n) != 0) return STATUS_BAD_VALUE;
    memcpy(p->data + p->size, v, n);
    p->size += n;
    return STATUS_OK;
}

static int p_get(AParcel *p, void *v, size_t n)
{
    if (!p || p->pos + n > p->size) return STATUS_BAD_VALUE;
    memcpy(v, p->data + p->pos, n);
    p->pos += n;
    return STATUS_OK;
}

binder_status_t AParcel_writeInt32(AParcel *p, int32_t v) { return p_put(p, &v, 4); }
binder_status_t AParcel_writeUint32(AParcel *p, uint32_t v) { return p_put(p, &v, 4); }
binder_status_t AParcel_writeInt64(AParcel *p, int64_t v) { return p_put(p, &v, 8); }

binder_status_t AParcel_writeString(AParcel *p, const char *s, int32_t len)
{
    if (!s || len < 0) return STATUS_BAD_VALUE;
    int32_t n = len + 1;
    int rc = p_put(p, &n, 4);
    if (rc != STATUS_OK) return rc;
    rc = p_put(p, s, (size_t)len);
    if (rc != STATUS_OK) return rc;
    uint8_t z = 0;
    return p_put(p, &z, 1);
}

binder_status_t AParcel_readInt32(const AParcel *p, int32_t *v) { return p_get((AParcel *)p, v, 4); }
binder_status_t AParcel_readUint32(const AParcel *p, uint32_t *v) { return p_get((AParcel *)p, v, 4); }
binder_status_t AParcel_readInt64(const AParcel *p, int64_t *v) { return p_get((AParcel *)p, v, 8); }

binder_status_t AParcel_readString(const AParcel *p, char **out, size_t *len)
{
    AParcel *q = (AParcel *)p;
    int32_t n = 0;
    int rc = p_get(q, &n, 4);
    if (rc != STATUS_OK || n <= 0 || q->pos + (size_t)n > q->size) return STATUS_BAD_VALUE;
    char *s = malloc((size_t)n);
    if (!s) return STATUS_UNKNOWN_ERROR;
    memcpy(s, q->data + q->pos, (size_t)n);
    q->pos += (size_t)n;
    s[n - 1] = '\0';
    *out = s;
    if (len) *len = (size_t)(n - 1);
    return STATUS_OK;
}

AParcel *AIBinder_prepareTransaction(AIBinder *b)
{
    (void)b;
    return AParcel_create();
}

binder_status_t AIBinder_transact(AIBinder *b, transaction_code_t code,
                                  AParcel **inout, AParcel **out, uint32_t flags)
{
    (void)flags;
    if (!b || !inout || ndk_init() != 0) return STATUS_BAD_VALUE;
    AParcel *in = *inout;
    size_t cap = 64 * 1024;
    uint8_t *ob = malloc(cap);
    if (!ob) return STATUS_UNKNOWN_ERROR;
    size_t osz = cap;
    int32_t rc = g_call((uint32_t)b->handle, code, in ? in->data : NULL,
                        in ? in->size : 0, ob, &osz);
    AParcel_delete(in);
    *inout = NULL;
    if (rc != 0) { free(ob); return STATUS_FAILED_TRANSACTION; }
    if (out) {
        AParcel *o = AParcel_create();
        if (!o) { free(ob); return STATUS_UNKNOWN_ERROR; }
        if (osz && p_put(o, ob, osz) != STATUS_OK) { AParcel_delete(o); free(ob); return STATUS_UNKNOWN_ERROR; }
        *out = o;
    }
    free(ob);
    return STATUS_OK;
}