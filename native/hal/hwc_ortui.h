/* SPDX-License-Identifier: LGPL-3.0-or-later */
#ifndef ORTUI_HWC_H
#define ORTUI_HWC_H
#include <stdint.h>

/*
 * hwcomposer_ortui —— 容器路线的合成器 HAL（HWC2 语义子集）
 *
 * SurfaceFlinger 在这条路线里不能直接把图层丢给 GPU，它调的是 composer HAL。
 * 这里提供同样的调用顺序：createLayer → setLayerBuffer / displayFrame / blendMode /
 * planeAlpha / z → validateDisplay → presentDisplay。合成结果落进软表面，再推给 fb。
 */

typedef struct hwc_ctx hwc_ctx_t;

enum {
    HWC_BLEND_NONE = 0,
    HWC_BLEND_PREMULTIPLIED = 1,
    HWC_BLEND_COVERAGE = 2,
};

hwc_ctx_t *hwc_create(int w, int h);
void hwc_destroy(hwc_ctx_t *c);

/* 返回 0 成功，layer 句柄通过 *out 带出 */
int hwc_create_layer(hwc_ctx_t *c, uint64_t *out);
int hwc_destroy_layer(hwc_ctx_t *c, uint64_t layer);

/* buffer 是 gralloc 的 native_handle_t */
int hwc_set_layer_buffer(hwc_ctx_t *c, uint64_t layer, const void *handle);
int hwc_set_layer_display_frame(hwc_ctx_t *c, uint64_t layer, int l, int t, int r, int b);
int hwc_set_layer_source_crop(hwc_ctx_t *c, uint64_t layer, float l, float t, float r, float b);
int hwc_set_layer_blend_mode(hwc_ctx_t *c, uint64_t layer, int mode);
int hwc_set_layer_plane_alpha(hwc_ctx_t *c, uint64_t layer, float alpha);
int hwc_set_layer_z(hwc_ctx_t *c, uint64_t layer, int z);
int hwc_set_layer_visible(hwc_ctx_t *c, uint64_t layer, int visible);
int hwc_set_background(hwc_ctx_t *c, uint32_t rgba);

int hwc_validate_display(hwc_ctx_t *c, int *num_types, uint32_t *types);
int hwc_present_display(hwc_ctx_t *c, int *retire_fence);

/* 把当前合成结果拷出来（SF 的 captureDisplay 走这条） */
int hwc_capture(hwc_ctx_t *c, uint32_t *out, int w, int h);
int hwc_surface_fd(hwc_ctx_t *c);

#endif