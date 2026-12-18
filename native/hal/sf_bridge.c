/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * sf_bridge.c —— 把 SurfaceFlinger 的事务接到 composer HAL 上
 *
 * 这里不实现完整的 ISurfaceComposer，只把「建层 / 给缓冲 / 摆位置 / 提交 / 截图」
 * 这几件事接住。客机里的显示服务按 binder 发事务，broker 按 handle 分发到这里，
 * 我们再调 hwc_*，最后 present 推给 fb —— 于是应用窗口能出现在屏幕上。
 */
#define _GNU_SOURCE
#include "sf_bridge.h"
#include "hwc_ortui.h"
#include "binder_broker.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static hwc_ctx_t *g_hwc = NULL;

static int32_t sf_handle(void *user, uint32_t code, const void *in, size_t insz,
                         void *out, size_t *outsz)
{
    (void)user;
    if (!g_hwc) return -1;
    size_t cap = outsz ? *outsz : 0;

    switch (code) {
    case SF_OP_CREATE_LAYER: {
        uint64_t id = 0;
        int rc = hwc_create_layer(g_hwc, &id);
        if (rc) return rc;
        if (cap < sizeof id) return -2;
        memcpy(out, &id, sizeof id);
        *outsz = sizeof id;
        return 0;
    }
    case SF_OP_DESTROY_LAYER: {
        uint64_t id;
        if (insz < sizeof id) return -2;
        memcpy(&id, in, sizeof id);
        return hwc_destroy_layer(g_hwc, id);
    }
    case SF_OP_SET_BUFFER: {
        if (insz < 16) return -2;
        uint64_t id, h;
        memcpy(&id, in, 8);
        memcpy(&h, (const char *)in + 8, 8);
        return hwc_set_layer_buffer(g_hwc, id, (const void *)(uintptr_t)h);
    }
    case SF_OP_SET_FRAME: {
        if (insz < 8 + 16) return -2;
        uint64_t id;
        int32_t r[4];
        memcpy(&id, in, 8);
        memcpy(r, (const char *)in + 8, 16);
        return hwc_set_layer_display_frame(g_hwc, id, r[0], r[1], r[2], r[3]);
    }
    case SF_OP_SET_Z: {
        if (insz < 12) return -2;
        uint64_t id; int32_t z;
        memcpy(&id, in, 8);
        memcpy(&z, (const char *)in + 8, 4);
        return hwc_set_layer_z(g_hwc, id, z);
    }
    case SF_OP_SET_ALPHA: {
        if (insz < 12) return -2;
        uint64_t id; float a;
        memcpy(&id, in, 8);
        memcpy(&a, (const char *)in + 8, 4);
        return hwc_set_layer_plane_alpha(g_hwc, id, a);
    }
    case SF_OP_SET_BLEND: {
        if (insz < 12) return -2;
        uint64_t id; int32_t m;
        memcpy(&id, in, 8);
        memcpy(&m, (const char *)in + 8, 4);
        return hwc_set_layer_blend_mode(g_hwc, id, m);
    }
    case SF_OP_PRESENT: {
        int32_t rc = (int32_t)hwc_present_display(g_hwc, NULL);
        if (cap >= 4) { memcpy(out, &rc, 4); *outsz = 4; }
        return 0;
    }
    case SF_OP_CAPTURE: {
        if (insz < 8) return -2;
        int32_t wh[2];
        memcpy(wh, in, 8);
        size_t need = (size_t)wh[0] * (size_t)wh[1] * 4;
        if (wh[0] <= 0 || wh[1] <= 0 || cap < need) return -2;
        if (hwc_capture(g_hwc, (uint32_t *)out, wh[0], wh[1])) return -3;
        *outsz = need;
        return 0;
    }
    case SF_OP_DISPLAY_INFO: {
        int32_t wh[2];
        /* hwc 的尺寸只能从 capture 反推，这里按注册时给的尺寸回 */
        extern int sf_bridge_size(int *w, int *h);
        sf_bridge_size(&wh[0], &wh[1]);
        if (cap < 8) return -2;
        memcpy(out, wh, 8);
        *outsz = 8;
        return 0;
    }
    }
    return -3;
}

static int g_w = 1080, g_h = 2400;

int sf_bridge_size(int *w, int *h)
{
    if (w) *w = g_w;
    if (h) *h = g_h;
    return 0;
}

int sf_bridge_install(int w, int h)
{
    if (w > 0) g_w = w;
    if (h > 0) g_h = h;
    if (!g_hwc) {
        g_hwc = hwc_create(g_w, g_h);
        if (!g_hwc) return -1;
    }
    int rc = ortui_binder_register(SF_SERVICE_NAME, sf_handle, NULL);
    if (rc) return rc;
    int handle = ortui_binder_handle_of(SF_SERVICE_NAME);
    printf("[sf] %s registered handle=%d display=%dx%d\n", SF_SERVICE_NAME, handle, g_w, g_h);
    return handle;
}

void sf_bridge_uninstall(void)
{
    ortui_binder_unregister(SF_SERVICE_NAME);
    if (g_hwc) { hwc_destroy(g_hwc); g_hwc = NULL; }
}