/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * libnativewindow 自检：按客机 NDK 应用的方式走一遍
 *   载入 HAL（libbinder_broker → gralloc.ortui → hwcomposer.ortui → libcomposer 的 sf_bridge）
 *   → ortui_ANativeWindow_create(32,32) → ANativeWindow_lock 写不透明绿
 *   → ANativeWindow_unlockAndPost（binder 事务建层/换缓冲/present）
 *   → 从 SurfaceFlinger 服务 CAPTURE 回读像素核对。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <dlfcn.h>
#include "sf_bridge.h"
int sf_bridge_install(int w, int h);

typedef struct ANativeWindow ANativeWindow;
typedef struct ANativeWindow_Buffer {
    int32_t width, height, stride, format;
    void *bits;
    uint32_t reserved[6];
} ANativeWindow_Buffer;

int main(void)
{
    void *b = dlopen("libbinder_broker.so", RTLD_NOW | RTLD_GLOBAL);
    if (!b) { printf("[nw] dlopen binder: %s\n", dlerror()); return 1; }
    int32_t (*call)(uint32_t, uint32_t, const void *, size_t, void *, size_t *) = dlsym(b, "ortui_binder_call");
    int32_t (*handle_of)(const char *) = dlsym(b, "ortui_binder_handle_of");
    if (!dlopen("gralloc.ortui.so", RTLD_NOW | RTLD_GLOBAL)) { printf("[nw] dlopen gralloc: %s\n", dlerror()); return 1; }
    if (sf_bridge_install(64, 48) <= 0) { printf("[nw] sf_bridge_install 失败\n"); return 1; }

    void *nh = dlopen("libnativewindow.so", RTLD_NOW | RTLD_GLOBAL);
    if (!nh) { printf("[nw] dlopen libnativewindow: %s\n", dlerror()); return 1; }
    ANativeWindow *(*create)(int, int, int) = dlsym(nh, "ortui_ANativeWindow_create");
    int32_t (*lock)(ANativeWindow *, ANativeWindow_Buffer *, void *) = dlsym(nh, "ANativeWindow_lock");
    int32_t (*post)(ANativeWindow *) = dlsym(nh, "ANativeWindow_unlockAndPost");
    void (*release)(ANativeWindow *) = dlsym(nh, "ANativeWindow_release");
    int32_t (*getw)(ANativeWindow *) = dlsym(nh, "ANativeWindow_getWidth");
    int32_t (*geth)(ANativeWindow *) = dlsym(nh, "ANativeWindow_getHeight");
    if (!create || !lock || !post || !release || !getw || !geth) { printf("[nw] 符号缺失\n"); return 1; }

    ANativeWindow *w = create(64, 48, 1);
    if (!w) { printf("[nw] create 失败\n"); return 1; }
    printf("[nw] window %dx%d\n", getw(w), geth(w));
    ANativeWindow_Buffer buf;
    if (lock(w, &buf, NULL) != 0) { printf("[nw] lock 失败\n"); return 1; }
    printf("[nw] lock %dx%d stride=%d bits=%p\n", buf.width, buf.height, buf.stride, buf.bits);
    uint32_t *p = (uint32_t *)buf.bits;
    for (int y = 0; y < buf.height; y++)
        for (int x = 0; x < buf.width; x++) p[(size_t)y * buf.stride + x] = 0xFF20C060u;
    int32_t rc = post(w);
    printf("[nw] unlockAndPost rc=%d\n", rc);
    release(w);

    int32_t h = handle_of(SF_SERVICE_NAME);
    int32_t wh[2] = { 64, 48 };
    static uint8_t px[64 * 48 * 4];
    size_t osz = sizeof px;
    rc = call((uint32_t)h, SF_OP_CAPTURE, wh, 8, px, &osz);
    uint32_t v = ((uint32_t *)px)[20 * 64 + 20];
    int r = v & 0xFF, g = (v >> 8) & 0xFF, bl = (v >> 16) & 0xFF;
    printf("[nw] capture rc=%d bytes=%zu center=%08x (r=%d g=%d b=%d)\n", rc, osz, v, r, g, bl);
    int ok = (rc == 0 && r == 0x60 && g == 0xC0 && bl == 0x20);
    printf("[nw] %s\n", ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
