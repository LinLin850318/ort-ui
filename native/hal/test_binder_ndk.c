/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * libbinder_ndk 自检：按 NDK 应用的方式调用
 *   注册 "ortui.test" 服务（code 7：读 i32 a、i64 b，回 i32 a+b 和字符串 "ok"）
 *   → AServiceManager_waitForService → AIBinder_prepareTransaction
 *   → AParcel_writeInt32(10) + AParcel_writeInt64(32)
 *   → AIBinder_transact → AParcel_readInt32=42、AParcel_readString="ok"。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

typedef struct AIBinder AIBinder;
typedef struct AParcel AParcel;
typedef int32_t binder_status_t;
extern int ortui_binder_register(const char *, int32_t (*)(void *, uint32_t, const void *, size_t, void *, size_t *), void *);
AIBinder *AServiceManager_waitForService(const char *instance);
AParcel *AIBinder_prepareTransaction(AIBinder *b);
binder_status_t AIBinder_transact(AIBinder *b, uint32_t code, AParcel **inout, AParcel **out, uint32_t flags);
void AIBinder_decStrong(AIBinder *b);
void AParcel_delete(AParcel *p);
binder_status_t AParcel_writeInt32(AParcel *p, int32_t v);
binder_status_t AParcel_writeInt64(AParcel *p, int64_t v);
binder_status_t AParcel_readInt32(const AParcel *p, int32_t *v);
binder_status_t AParcel_readString(const AParcel *p, char **out, size_t *len);

static int32_t svc(void *user, uint32_t code, const void *in, size_t in_size, void *out, size_t *out_size)
{
    (void)user; (void)in_size;
    if (code != 7) return -3;
    int32_t a = 0; int64_t b = 0;
    memcpy(&a, in, 4); memcpy(&b, (const char *)in + 4, 8);
    int32_t sum = (int32_t)(a + b);
    int32_t n = 3; /* "ok" + 结尾 0 */
    memcpy(out, &sum, 4);
    memcpy((char *)out + 4, &n, 4);
    memcpy((char *)out + 8, "ok", 3);
    *out_size = 11;
    return 0;
}

int main(void)
{
    int ok = 1;
    int rc = ortui_binder_register("ortui.test", svc, NULL);
    printf("[ndk] register rc=%d\n", rc);
    if (rc != 0) return 1;
    AIBinder *b = AServiceManager_waitForService("ortui.test");
    printf("[ndk] waitForService -> %p\n", (void *)b);
    if (!b) return 1;
    AParcel *in = AIBinder_prepareTransaction(b);
    AParcel_writeInt32(in, 10);
    AParcel_writeInt64(in, 32);
    AParcel *out = NULL;
    binder_status_t st = AIBinder_transact(b, 7, &in, &out, 0);
    printf("[ndk] transact status=%d in=%p out=%p\n", st, (void *)in, (void *)out);
    if (st != 0 || !out) return 1;
    int32_t sum = 0;
    AParcel_readInt32(out, &sum);
    char *s = NULL; size_t slen = 0;
    AParcel_readString(out, &s, &slen);
    printf("[ndk] reply sum=%d string=%s(len=%zu)\n", sum, s ? s : "(null)", slen);
    if (sum != 42 || !s || strcmp(s, "ok") != 0 || slen != 2) ok = 0;
    free(s);
    AParcel_delete(out);
    AIBinder_decStrong(b);
    printf("[ndk] %s\n", ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
