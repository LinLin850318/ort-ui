/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * 合成器自检（宿主/真机通用）：
 *   gralloc 分配两块 buffer → 填成纯色/棋盘 → 建两层 → 设几何/alpha/z → present
 *   → capture 读回，逐点核对混合结果。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <dlfcn.h>
#include "hwc_ortui.h"

typedef const void *bh;
static void *at(void *p, size_t off) { void *v; memcpy(&v, (char*)p + off, sizeof v); return v; }

int main(int argc, char **argv)
{
    const char *so = argc > 1 ? argv[1] : "gralloc.ortui.so";
    void *gh = dlopen(so, RTLD_NOW);
    if (!gh) { printf("dlopen gralloc: %s\n", dlerror()); return 1; }
    void *(*getmod)(void) = dlsym(gh, "ortui_gralloc_module");
    char *mod = getmod();
    int (*open_)(void*, const char*, void**) = at(at(mod, 32), 0);
    void *dev = NULL;
    if (open_(mod, "gpu0", &dev)) { printf("gralloc open fail\n"); return 1; }
    int (*alloc_)(void*, int,int,int,int, bh*, int*) = at(dev, 72);
    int (*free_)(void*, bh) = at(dev, 80);

    /* 背景层：整屏红色 */
    bh bg = NULL; int stride = 0;
    alloc_(dev, 64, 48, 1, 0x40, &bg, &stride);
    int S = 0, W = 0, H = 0;
    void *(*gmap)(const void*, int*, int*, int*) = dlsym(gh, "ortui_gralloc_map");
    void (*gunmap)(const void*) = dlsym(gh, "ortui_gralloc_unmap");
    uint32_t *p = gmap(bg, &S, &W, &H);
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++)
        p[(size_t)y*S + x] = 0xFF0000FFu;   /* A=FF B=00 G=00 R=FF → 红 */
    gunmap(bg);

    /* 上层：半透明绿色，覆盖左半 */
    bh top = NULL; int stride2 = 0;
    alloc_(dev, 32, 32, 1, 0x40, &top, &stride2);
    p = gmap(top, &S, &W, &H);
    for (int y = 0; y < H; y++) for (int x = 0; x < W; x++)
        p[(size_t)y*S + x] = 0x8000FF00u;   /* A=80 G=FF → 半透明绿 */
    gunmap(top);

    hwc_ctx_t *c = hwc_create(64, 48);
    uint64_t l1 = 0, l2 = 0;
    hwc_create_layer(c, &l1);
    hwc_set_layer_buffer(c, l1, bg);
    hwc_set_layer_display_frame(c, l1, 0, 0, 64, 48);
    hwc_set_layer_z(c, l1, 0);

    hwc_create_layer(c, &l2);
    hwc_set_layer_buffer(c, l2, top);
    hwc_set_layer_display_frame(c, l2, 0, 0, 32, 32);
    hwc_set_layer_blend_mode(c, l2, HWC_BLEND_PREMULTIPLIED);
    hwc_set_layer_z(c, l2, 1);

    hwc_present_display(c, NULL);

    uint32_t out[64 * 48];
    hwc_capture(c, out, 64, 48);
    uint32_t inside = out[10 * 64 + 10];   /* 上层覆盖区 */
    uint32_t outside = out[40 * 64 + 50];  /* 只有背景 */

    int ok = 1;
    if ((outside & 0xFF) < 200 || ((outside >> 8) & 0xFF) > 40) { printf("背景层错: %08x\n", outside); ok = 0; }
    int ir = inside & 0xFF, ig = (inside >> 8) & 0xFF;
    if (ig < 100 || ir > 160) { printf("混合错: %08x\n", inside); ok = 0; }

    /* 导出 PPM 肉眼可看 */
    const char *ppm = argc > 2 ? argv[2] : "hwc_out.ppm";
    FILE *f = fopen(ppm, "wb");
    if (f) {
        fprintf(f, "P6\n64 48\n255\n");
        for (int y = 0; y < 48; y++) for (int x = 0; x < 64; x++) {
            uint32_t v = out[y * 64 + x];
            unsigned char rgb[3] = { (unsigned char)(v & 0xFF), (unsigned char)((v >> 8) & 0xFF), (unsigned char)((v >> 16) & 0xFF) };
            fwrite(rgb, 1, 3, f);
        }
        fclose(f);
    }

    printf("inside=%08x (r=%d g=%d) outside=%08x (r=%d)\n", inside, ir, ig, outside, outside & 0xFF);
    printf("HWC %s\n", ok ? "PASS" : "FAIL");
    hwc_destroy(c);
    free_(dev, bg);
    free_(dev, top);
    return ok ? 0 : 1;
}
