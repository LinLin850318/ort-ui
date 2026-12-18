/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * SurfaceFlinger 桥自检：整个调用链按客机的方式走一遍
 *   gralloc 分配 buffer → sf_bridge_install（注册进 binder broker）
 *   → 通过 broker 发 CREATE_LAYER / SET_BUFFER / SET_FRAME / SET_Z / PRESENT
 *   → 再从 CAPTURE 取回像素核对。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <dlfcn.h>
#include "sf_bridge.h"

typedef const void *bh;
static void *at(void *p, size_t off) { void *v; memcpy(&v, (char*)p + off, sizeof v); return v; }

int sf_bridge_size(int *w, int *h);
int ortui_binder_register(const char *, int32_t (*)(void*, uint32_t, const void*, size_t, void*, size_t*), void*);
int ortui_binder_handle_of(const char *);
int32_t ortui_binder_call(uint32_t, uint32_t, const void*, size_t, void*, size_t*);

int main(int argc, char **argv)
{
    const char *so = argc > 1 ? argv[1] : "gralloc.ortui.so";
    void *gh = dlopen(so, RTLD_NOW | RTLD_GLOBAL);
    if (!gh) { printf("dlopen gralloc: %s\n", dlerror()); return 1; }
    void *(*getmod)(void) = dlsym(gh, "ortui_gralloc_module");
    void *(*gmap)(const void*, int*, int*, int*) = dlsym(gh, "ortui_gralloc_map");
    void (*gunmap)(const void*) = dlsym(gh, "ortui_gralloc_unmap");
    char *mod = getmod();
    int (*open_)(void*, const char*, void**) = at(at(mod, 32), 0);
    void *dev = NULL;
    open_(mod, "gpu0", &dev);
    int (*alloc_)(void*, int,int,int,int, bh*, int*) = at(dev, 72);
    int (*free_)(void*, bh) = at(dev, 80);

    bh buf = NULL; int st = 0;
    alloc_(dev, 32, 32, 1, 0x40, &buf, &st);
    int S = 0, W = 0, H = 0;
    uint32_t *px = gmap(buf, &S, &W, &H);
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++)
        px[(size_t)y*S + x] = 0xFF20C060u;  /* 不透明绿 */
    gunmap(buf);

    int h = sf_bridge_install(64, 48);
    printf("[sf] install handle=%d\n", h);
    if (h <= 0) { printf("SF FAIL (register)\n"); return 1; }

    uint64_t layer = 0; size_t outsz = sizeof layer;
    int32_t rc = ortui_binder_call((uint32_t)h, SF_OP_CREATE_LAYER, NULL, 0, &layer, &outsz);
    printf("[sf] create layer rc=%d id=%llu\n", rc, (unsigned long long)layer);

    uint8_t arg[24];
    memcpy(arg, &layer, 8); memcpy(arg + 8, &(uint64_t){(uint64_t)(uintptr_t)buf}, 8);
    ortui_binder_call((uint32_t)h, SF_OP_SET_BUFFER, arg, 16, NULL, NULL);

    int32_t frame[4] = {0, 0, 64, 48};
    memcpy(arg, &layer, 8); memcpy(arg + 8, frame, 16);
    ortui_binder_call((uint32_t)h, SF_OP_SET_FRAME, arg, 24, NULL, NULL);

    int32_t z = 0;
    memcpy(arg, &layer, 8); memcpy(arg + 8, &z, 4);
    ortui_binder_call((uint32_t)h, SF_OP_SET_Z, arg, 12, NULL, NULL);

    ortui_binder_call((uint32_t)h, SF_OP_PRESENT, NULL, 0, NULL, NULL);

    int32_t wh[2] = {64, 48};
    static uint8_t pixels[64 * 48 * 4];
    outsz = sizeof pixels;
    rc = ortui_binder_call((uint32_t)h, SF_OP_CAPTURE, wh, 8, pixels, &outsz);
    printf("[sf] capture rc=%d bytes=%zu\n", rc, outsz);
    uint32_t *p32 = (uint32_t *)pixels;
    uint32_t c = p32[20 * 64 + 20];
    int r = c & 0xFF, g2 = (c >> 8) & 0xFF, b = (c >> 16) & 0xFF;
    printf("[sf] center=%08x (r=%d g=%d b=%d)\n", c, r, g2, b);

    /* 合成结果应当就是不透明绿原色 0x20C060 */
    int ok = (r == 0x60 && g2 == 0xC0 && b == 0x20);
    printf("SF %s\n", ok ? "PASS" : "FAIL");
    sf_bridge_uninstall();
    free_(dev, buf);
    return ok ? 0 : 1;
}
