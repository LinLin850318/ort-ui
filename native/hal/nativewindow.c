/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * nativewindow.c —— 客机侧 ANativeWindow 替代层（对标 AndVM 的 a16_libnativewindow / libui）
 *
 * 真实 Android 里 NDK 应用通过 ANativeWindow_lock / unlockAndPost 拿到一块像素缓冲，
 * 再交给 SurfaceFlinger 送显。容器里没有 SwiftShader 式的框架，这里把这条链路接到
 * 自研 HAL 上：
 *   ANativeWindow_create → gralloc.ortui.so 分配并 mmap 一块 buffer（memfd 背衬）
 *   ANativeWindow_lock   → 返回 bits/width/height/stride/format，应用直接写像素
 *   ANativeWindow_unlockAndPost → 通过 binder broker 调 "SurfaceFlinger"：
 *       CREATE_LAYER（首次）→ SET_BUFFER → SET_FRAME → SET_Z → PRESENT
 *
 * 导出符号与 android/native_window.h 对齐（ANativeWindow_acquire/release、
 * _getWidth/_getHeight/_getFormat、_setBuffersGeometry、_lock、_unlockAndPost），
 * 另加 ortui 的创建入口 ortui_ANativeWindow_create(w, h, format)。
 * 依赖的 libbinder_broker.so / gralloc.ortui.so 用 dlopen(RTLD_GLOBAL) 打开，
 * 保证和 libcomposer.so 里 sf_bridge 用的是同一个 broker 实例。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <dlfcn.h>

#include "sf_bridge.h"

#define NAW_MAGIC 0x4E415731 /* 'NAW1' */
#define FMT_RGBA_8888 1
#define FMT_RGBX_8888 2
#define FMT_BGRA_8888 5

typedef const void *bh;
static void *at(void *p, size_t off) { void *v; memcpy(&v, (char *)p + off, sizeof v); return v; }

typedef struct ANativeWindow_Buffer {
    int32_t width, height, stride, format;
    void *bits;
    uint32_t reserved[6];
} ANativeWindow_Buffer;

typedef struct ANativeWindow {
    int32_t magic;
    int32_t refs;
    int32_t width, height, format;
    int32_t alloc_w, alloc_h;
    bh buf;
    uint32_t *px;
    int32_t stride, bw, bh_;
    /* gralloc */
    void *gmod, *gdev;
    bh (*alloc_)(void *, int, int, int, int, bh *, int *);
    void (*free_)(void *, bh);
    uint32_t *(*gmap)(bh, int *, int *, int *);
    void (*gunmap)(bh);
    /* binder */
    int32_t (*call)(uint32_t, uint32_t, const void *, size_t, void *, size_t *);
    int32_t (*handle_of)(const char *);
    uint32_t sf_handle;
    uint64_t layer;
} ANativeWindow;

static int g_inited;
static int32_t (*g_binder_call)(uint32_t, uint32_t, const void *, size_t, void *, size_t *);
static int32_t (*g_handle_of)(const char *);
static void *g_gmod;
static bh (*g_alloc)(void *, int, int, int, int, bh *, int *);
static void (*g_free)(void *, bh);
static uint32_t *(*g_gmap)(bh, int *, int *, int *);
static void (*g_gunmap)(bh);

static int hal_init(void)
{
    if (g_inited) return 0;
    /* 先看进程里是否已经导出 binder broker（静态自检/宿主进程直接链了它），没有再 dlopen */
    g_binder_call = dlsym(RTLD_DEFAULT, "ortui_binder_call");
    g_handle_of = dlsym(RTLD_DEFAULT, "ortui_binder_handle_of");
    if (!g_binder_call || !g_handle_of) {
        void *b = dlopen("libbinder_broker.so", RTLD_NOW | RTLD_GLOBAL);
        if (!b) { fprintf(stderr, "[nativewindow] dlopen libbinder_broker.so: %s\n", dlerror()); return -1; }
        g_binder_call = dlsym(b, "ortui_binder_call");
        g_handle_of = dlsym(b, "ortui_binder_handle_of");
    }
    void *g = dlopen("gralloc.ortui.so", RTLD_NOW | RTLD_GLOBAL);
    if (!g) { fprintf(stderr, "[nativewindow] dlopen gralloc.ortui.so: %s\n", dlerror()); return -1; }
    void *(*getmod)(void) = dlsym(g, "ortui_gralloc_module");
    g_gmap = dlsym(g, "ortui_gralloc_map");
    g_gunmap = dlsym(g, "ortui_gralloc_unmap");
    if (!g_binder_call || !g_handle_of || !getmod || !g_gmap || !g_gunmap) {
        fprintf(stderr, "[nativewindow] HAL 符号缺失\n");
        return -1;
    }
    g_gmod = getmod();
    if (!g_gmod) return -1;
    int (*open_)(void *, const char *, void **) = at(at(g_gmod, 32), 0);
    void *dev = NULL;
    if (!open_ || open_(g_gmod, "gpu0", &dev) != 0 || !dev) {
        fprintf(stderr, "[nativewindow] gralloc open 失败\n");
        return -1;
    }
    g_alloc = at(dev, 72);
    g_free = at(dev, 80);
    g_inited = 1;
    return 0;
}

static int attach_buffer(ANativeWindow *w, int bw, int bh_)
{
    int st = 0;
    bh buf = NULL;
    int stride = 0, mw = 0, mh = 0;
    if (g_alloc(g_gmod, bw, bh_, w->format, 0x40 /* GRALLOC_USAGE_* 位 */, &buf, &st) != 0 || !buf) {
        fprintf(stderr, "[nativewindow] gralloc alloc %dx%d 失败 st=%d\n", bw, bh_, st);
        return -1;
    }
    uint32_t *px = g_gmap(buf, &stride, &mw, &mh);
    if (!px) { g_free(g_gmod, buf); return -1; }
    w->buf = buf; w->px = px; w->stride = stride; w->bw = mw; w->bh_ = mh;
    w->alloc_w = bw; w->alloc_h = bh_;
    return 0;
}

static void detach_buffer(ANativeWindow *w)
{
    if (w->buf) { g_gunmap(w->buf); g_free(g_gmod, w->buf); w->buf = NULL; w->px = NULL; }
}

ANativeWindow *ortui_ANativeWindow_create(int width, int height, int format)
{
    if (width <= 0 || height <= 0) return NULL;
    if (hal_init() != 0) return NULL;
    ANativeWindow *w = calloc(1, sizeof *w);
    if (!w) return NULL;
    w->magic = NAW_MAGIC;
    w->refs = 1;
    w->width = width; w->height = height;
    w->format = format ? format : FMT_RGBA_8888;
    w->call = g_binder_call;
    w->handle_of = g_handle_of;
    if (attach_buffer(w, width, height) != 0) { free(w); return NULL; }
    return w;
}

void ANativeWindow_acquire(ANativeWindow *w) { if (w && w->magic == NAW_MAGIC) w->refs++; }

void ANativeWindow_release(ANativeWindow *w)
{
    if (!w || w->magic != NAW_MAGIC) return;
    if (--w->refs > 0) return;
    detach_buffer(w);
    w->magic = 0;
    free(w);
}

int32_t ANativeWindow_getWidth(ANativeWindow *w) { return w ? w->width : -1; }
int32_t ANativeWindow_getHeight(ANativeWindow *w) { return w ? w->height : -1; }
int32_t ANativeWindow_getFormat(ANativeWindow *w) { return w ? w->format : -1; }

int32_t ANativeWindow_setBuffersGeometry(ANativeWindow *w, int32_t width, int32_t height, int32_t format)
{
    if (!w || w->magic != NAW_MAGIC) return -1;
    int nw = width > 0 ? width : w->width;
    int nh = height > 0 ? height : w->height;
    int nf = format ? format : w->format;
    if (nw == w->alloc_w && nh == w->alloc_h && nf == w->format) { w->width = nw; w->height = nh; return 0; }
    detach_buffer(w);
    w->format = nf; w->width = nw; w->height = nh;
    if (attach_buffer(w, nw, nh) != 0) return -1;
    w->layer = 0; /* 尺寸变了，旧层失效，下次 post 重建 */
    return 0;
}

int32_t ANativeWindow_lock(ANativeWindow *w, ANativeWindow_Buffer *out, void *dirty)
{
    (void)dirty;
    if (!w || w->magic != NAW_MAGIC || !out || !w->px) return -1;
    memset(out, 0, sizeof *out);
    out->width = w->bw; out->height = w->bh_;
    out->stride = w->stride; out->format = w->format;
    out->bits = w->px;
    return 0;
}

/* 把窗口内容交给冒充 SurfaceFlinger 的 sf_bridge：首帧建层，之后每帧换 buffer 并 present */
int32_t ANativeWindow_unlockAndPost(ANativeWindow *w)
{
    if (!w || w->magic != NAW_MAGIC || !w->buf) return -1;
    if (!w->sf_handle) {
        w->sf_handle = (uint32_t)w->handle_of(SF_SERVICE_NAME);
        if ((int32_t)w->sf_handle <= 0) {
            fprintf(stderr, "[nativewindow] 没找到 %s 服务\n", SF_SERVICE_NAME);
            return -1;
        }
    }
    size_t osz = sizeof w->layer;
    if (!w->layer) {
        int32_t rc = w->call(w->sf_handle, SF_OP_CREATE_LAYER, NULL, 0, &w->layer, &osz);
        if (rc != 0 || !w->layer) { fprintf(stderr, "[nativewindow] create layer rc=%d\n", rc); return -1; }
    }
    uint8_t arg[24];
    uint64_t ptr = (uint64_t)(uintptr_t)w->buf;
    memcpy(arg, &w->layer, 8); memcpy(arg + 8, &ptr, 8);
    if (getenv("NW_DEBUG")) fprintf(stderr, "[nw] layer=%llu handle=%p px0=%08x\n", (unsigned long long)w->layer, w->buf, w->px ? w->px[0] : 0);
    int32_t rc = w->call(w->sf_handle, SF_OP_SET_BUFFER, arg, 16, NULL, NULL);
    if (rc != 0) return rc;
    int32_t frame[4] = { 0, 0, w->width, w->height };
    memcpy(arg + 8, frame, 16);
    rc = w->call(w->sf_handle, SF_OP_SET_FRAME, arg, 24, NULL, NULL);
    if (rc != 0) return rc;
    int32_t z = 0;
    memcpy(arg + 8, &z, 4);
    rc = w->call(w->sf_handle, SF_OP_SET_Z, arg, 12, NULL, NULL);
    if (rc != 0) return rc;
    return w->call(w->sf_handle, SF_OP_PRESENT, NULL, 0, NULL, NULL);
}