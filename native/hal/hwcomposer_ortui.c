/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * hwcomposer_ortui.c —— 合成器 HAL（软件合成 + 推帧）
 *
 * 图层模型和 HWC2 对齐：每层有自己的 buffer（gralloc 句柄）、显示矩形、源裁剪、
 * 混合模式、平面 alpha、z 序。presentDisplay 时按 z 从小到大把每层采样贴进
 * 软件表面，再 ag_present() 推给 /dev/graphics/fb0。
 *
 * 采样是双线性 + 三种混合模式（NONE / PREMULTIPLIED / COVERAGE），足够跑起
 * SurfaceFlinger 的常规层（壁纸、应用窗口、状态栏、输入法）。
 */
#define _GNU_SOURCE
#include "hwc_ortui.h"
#include "andgfx.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dlfcn.h>

#define MAX_LAYERS 32

typedef struct {
    int used;
    uint64_t id;
    const void *handle;        /* native_handle_t* */
    int has_buffer;
    int l, t, r, b;            /* 显示矩形 */
    float sl, st, sr, sb;      /* 源裁剪（归一化） */
    int blend;
    float alpha;
    int z;
    int visible;
} hwc_layer_t;

struct hwc_ctx {
    int w, h;
    AgSurface *surf;
    hwc_layer_t layers[MAX_LAYERS];
    uint64_t next_id;
    uint32_t bg;
    int presented;
    void *gralloc;
    void *(*g_map)(const void *, int *, int *, int *);
    void (*g_unmap)(const void *);
};

static void *open_gralloc(hwc_ctx_t *c)
{
    if (c->gralloc) return c->gralloc;
    /* 注意：不能把 getenv() 直接放进数组首项——没设环境变量时它是 NULL，
     * 会把 cands[] 提前截断成空表，dlopen 一次都不跑。 */
    const char *envso = getenv("ORTUI_GRALLOC_SO");
    const char *cands[] = {
        envso && *envso ? envso : "gralloc.ortui.so",
        "gralloc.ortui.so", "libgralloc.ortui.so", "./gralloc.ortui.so", NULL
    };
    for (int i = 0; cands[i]; i++) {
        void *h = dlopen(cands[i], RTLD_NOW);
        if (!h) continue;
        c->g_map = (void *(*)(const void *, int *, int *, int *))dlsym(h, "ortui_gralloc_map");
        c->g_unmap = (void (*)(const void *))dlsym(h, "ortui_gralloc_unmap");
        if (c->g_map && c->g_unmap) { c->gralloc = h; return h; }
        dlclose(h);
    }
    return NULL;
}

hwc_ctx_t *hwc_create(int w, int h)
{
    hwc_ctx_t *c = (hwc_ctx_t *)calloc(1, sizeof(*c));
    if (!c) return NULL;
    c->w = w > 0 ? w : 1080;
    c->h = h > 0 ? h : 2400;
    c->surf = ag_surface_new(c->w, c->h);
    if (!c->surf) { free(c); return NULL; }
    c->next_id = 1;
    c->bg = 0xFF000000u;   /* 不透明黑 */
    open_gralloc(c);
    return c;
}

void hwc_destroy(hwc_ctx_t *c)
{
    if (!c) return;
    ag_surface_free(c->surf);
    if (c->gralloc) dlclose(c->gralloc);
    free(c);
}

static hwc_layer_t *find(hwc_ctx_t *c, uint64_t id)
{
    for (int i = 0; i < MAX_LAYERS; i++)
        if (c->layers[i].used && c->layers[i].id == id) return &c->layers[i];
    return NULL;
}

int hwc_create_layer(hwc_ctx_t *c, uint64_t *out)
{
    if (!c) return -1;
    for (int i = 0; i < MAX_LAYERS; i++) {
        if (c->layers[i].used) continue;
        hwc_layer_t *L = &c->layers[i];
        memset(L, 0, sizeof(*L));
        L->used = 1;
        L->id = c->next_id++;
        L->l = 0; L->t = 0; L->r = c->w; L->b = c->h;
        L->sl = 0; L->st = 0; L->sr = 1; L->sb = 1;
        L->blend = HWC_BLEND_PREMULTIPLIED;
        L->alpha = 1.0f;
        L->visible = 1;
        if (out) *out = L->id;
        return 0;
    }
    return -2;
}

int hwc_destroy_layer(hwc_ctx_t *c, uint64_t layer)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    if (L->handle && c->g_unmap) c->g_unmap(L->handle);
    memset(L, 0, sizeof(*L));
    return 0;
}

int hwc_set_layer_buffer(hwc_ctx_t *c, uint64_t layer, const void *handle)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    if (L->handle && L->handle != handle && c->g_unmap) c->g_unmap(L->handle);
    L->handle = handle;
    L->has_buffer = handle != NULL;
    return 0;
}

int hwc_set_layer_display_frame(hwc_ctx_t *c, uint64_t layer, int l, int t, int r, int b)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    L->l = l; L->t = t; L->r = r; L->b = b;
    return 0;
}

int hwc_set_layer_source_crop(hwc_ctx_t *c, uint64_t layer, float l, float t, float r, float b)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    L->sl = l; L->st = t; L->sr = r; L->sb = b;
    return 0;
}

int hwc_set_layer_blend_mode(hwc_ctx_t *c, uint64_t layer, int mode)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    L->blend = mode;
    return 0;
}

int hwc_set_layer_plane_alpha(hwc_ctx_t *c, uint64_t layer, float alpha)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    if (alpha < 0) alpha = 0;
    if (alpha > 1) alpha = 1;
    L->alpha = alpha;
    return 0;
}

int hwc_set_layer_z(hwc_ctx_t *c, uint64_t layer, int z)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    L->z = z;
    return 0;
}

int hwc_set_layer_visible(hwc_ctx_t *c, uint64_t layer, int visible)
{
    hwc_layer_t *L = find(c, layer);
    if (!L) return -1;
    L->visible = visible;
    return 0;
}

int hwc_set_background(hwc_ctx_t *c, uint32_t rgba)
{
    if (!c) return -1;
    c->bg = rgba;
    return 0;
}

/* 合成：按 z 升序，双线性采样 + 混合 */
static void composite(hwc_ctx_t *c)
{
    ag_surface_clear(c->surf, c->bg);

    int order[MAX_LAYERS], n = 0;
    for (int i = 0; i < MAX_LAYERS; i++)
        if (c->layers[i].used && c->layers[i].visible && c->layers[i].has_buffer) order[n++] = i;
    /* 插入排序，层数很少 */
    for (int i = 1; i < n; i++) {
        int k = order[i], j = i - 1;
        while (j >= 0 && c->layers[order[j]].z > c->layers[k].z) { order[j + 1] = order[j]; j--; }
        order[j + 1] = k;
    }

    for (int oi = 0; oi < n; oi++) {
        hwc_layer_t *L = &c->layers[order[oi]];
        int bw = 0, bh = 0, bstride = 0;
        const uint32_t *src = NULL;
        if (c->g_map) src = (const uint32_t *)c->g_map(L->handle, &bstride, &bw, &bh);
        if (!src) continue;

        int x0 = L->l < 0 ? 0 : L->l;
        int y0 = L->t < 0 ? 0 : L->t;
        int x1 = L->r > c->w ? c->w : L->r;
        int y1 = L->b > c->h ? c->h : L->b;
        int dw = L->r - L->l, dh = L->b - L->t;
        if (dw <= 0 || dh <= 0) continue;

        for (int y = y0; y < y1; y++) {
            float v = ((float)(y - L->t) + 0.5f) / (float)dh;
            float sy = L->st + v * (L->sb - L->st);
            int iy = (int)(sy * bh);
            if (iy < 0) iy = 0;
            if (iy >= bh) iy = bh - 1;
            for (int x = x0; x < x1; x++) {
                float u = ((float)(x - L->l) + 0.5f) / (float)dw;
                float sx = L->sl + u * (L->sr - L->sl);
                int ix = (int)(sx * bw);
                if (ix < 0) ix = 0;
                if (ix >= bw) ix = bw - 1;

                uint32_t p = src[(size_t)iy * bstride + ix];
                float sa = (float)((p >> 24) & 0xFF) / 255.0f * L->alpha;
                if (L->blend == HWC_BLEND_NONE) sa = 1.0f;
                if (sa <= 0.0f) continue;

                float sr = (float)(p & 0xFF), sg = (float)((p >> 8) & 0xFF), sb2 = (float)((p >> 16) & 0xFF);
                if (L->blend == HWC_BLEND_COVERAGE) {
                    /* coverage：源色视为非预乘，按 alpha 摊开 */
                    sr *= sa; sg *= sa; sb2 *= sa;
                } else if (L->blend == HWC_BLEND_PREMULTIPLIED) {
                    /* 预乘：颜色已含 alpha，只按 plane alpha 缩 */
                    if (L->alpha < 1.0f) { sr *= L->alpha; sg *= L->alpha; sb2 *= L->alpha; }
                }

                uint32_t *dstp = &c->surf->px[(size_t)y * c->surf->stride + x];
                uint32_t d = *dstp;
                float dr = (float)(d & 0xFF), dg = (float)((d >> 8) & 0xFF), db = (float)((d >> 16) & 0xFF);

                float inv = 1.0f - sa;
                float rr = sr + dr * inv;
                float gg = sg + dg * inv;
                float bb = sb2 + db * inv;
                if (rr > 255) rr = 255; if (gg > 255) gg = 255; if (bb > 255) bb = 255;

                uint32_t out = 0xFF000000u
                    | ((uint32_t)(bb + 0.5f) << 16)
                    | ((uint32_t)(gg + 0.5f) << 8)
                    | (uint32_t)(rr + 0.5f);
                *dstp = out;
            }
        }
        if (c->g_unmap) c->g_unmap(L->handle);
    }
}

int hwc_validate_display(hwc_ctx_t *c, int *num_types, uint32_t *types)
{
    (void)c;
    if (num_types) *num_types = 0;
    if (types) types[0] = 0;
    return 0;
}

int hwc_present_display(hwc_ctx_t *c, int *retire_fence)
{
    if (!c) return -1;
    composite(c);
    ag_present(c->surf);
    c->presented = 1;
    if (retire_fence) *retire_fence = -1;
    return 0;
}

int hwc_capture(hwc_ctx_t *c, uint32_t *out, int w, int h)
{
    if (!c || !out) return -1;
    if (!c->presented) composite(c);
    for (int y = 0; y < h; y++) {
        int sy = y * c->h / (h > 0 ? h : 1);
        if (sy >= c->h) sy = c->h - 1;
        for (int x = 0; x < w; x++) {
            int sx = x * c->w / (w > 0 ? w : 1);
            if (sx >= c->w) sx = c->w - 1;
            out[(size_t)y * w + x] = c->surf->px[(size_t)sy * c->surf->stride + sx];
        }
    }
    return 0;
}

int hwc_surface_fd(hwc_ctx_t *c) { (void)c; return -1; }