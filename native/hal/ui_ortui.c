/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * ui_ortui.c —— 客机侧 libui 精简替代层（对标 AndVM 的 a16_libui，vc131）
 *
 * 说明（不冒充 AOSP C++ ABI）：AOSP 的 libui 是 C++ 库（android::ui::Rect / Region /
 * Size / FloatRect / Transform，C++ 修饰符号）。本层先用纯 C 提供同样的几何语义，
 * 导出符号为 ui_*，客机应用需按 native/hal/ui_ortui.h 声明调用；与 AOSP 头文件的
 * C++ 修饰名并不逐位兼容，这一点在文档里写明。
 *
 *   ui_rect: init/width/height/is_empty/contains/intersect
 *   ui_size: ui_size_make
 *   ui_region: create/destroy/add_rect/union/contains/count/clear（矩形列表，最多 32 个）
 */
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef struct ui_rect { int32_t left, top, right, bottom; } ui_rect;
typedef struct ui_size { int32_t width, height; } ui_size;

#define UI_REGION_MAX 32
typedef struct ui_region { ui_rect rects[UI_REGION_MAX]; int count; } ui_region;

void ui_rect_init(ui_rect *r, int32_t l, int32_t t, int32_t rr, int32_t b)
{
    if (!r) return;
    r->left = l; r->top = t; r->right = rr; r->bottom = b;
}

int32_t ui_rect_width(const ui_rect *r) { return (r && r->right > r->left) ? r->right - r->left : 0; }
int32_t ui_rect_height(const ui_rect *r) { return (r && r->bottom > r->top) ? r->bottom - r->top : 0; }
int ui_rect_is_empty(const ui_rect *r) { return !r || r->right <= r->left || r->bottom <= r->top; }

int ui_rect_contains(const ui_rect *r, int32_t x, int32_t y)
{
    return r && x >= r->left && x < r->right && y >= r->top && y < r->bottom;
}

int ui_rect_intersect(const ui_rect *a, const ui_rect *b, ui_rect *out)
{
    if (!a || !b || !out) return 0;
    ui_rect t = { a->left > b->left ? a->left : b->left, a->top > b->top ? a->top : b->top,
                  a->right < b->right ? a->right : b->right, a->bottom < b->bottom ? a->bottom : b->bottom };
    if (t.right <= t.left || t.bottom <= t.top) return 0;
    *out = t;
    return 1;
}

ui_size ui_size_make(int32_t w, int32_t h) { ui_size s = { w, h }; return s; }

ui_region *ui_region_create(void)
{
    ui_region *r = calloc(1, sizeof *r);
    return r;
}

void ui_region_destroy(ui_region *r) { free(r); }
void ui_region_clear(ui_region *r) { if (r) r->count = 0; }
int ui_region_count(const ui_region *r) { return r ? r->count : 0; }

int ui_region_add_rect(ui_region *r, const ui_rect *rc)
{
    if (!r || !rc || ui_rect_is_empty(rc)) return -1;
    if (r->count >= UI_REGION_MAX) return -1;
    r->rects[r->count++] = *rc;
    return 0;
}

int ui_region_union(ui_region *dst, const ui_region *src)
{
    if (!dst || !src) return -1;
    for (int i = 0; i < src->count; i++) {
        if (dst->count >= UI_REGION_MAX) return -1;
        dst->rects[dst->count++] = src->rects[i];
    }
    return 0;
}

int ui_region_contains(const ui_region *r, int32_t x, int32_t y)
{
    if (!r) return 0;
    for (int i = 0; i < r->count; i++)
        if (ui_rect_contains(&r->rects[i], x, y)) return 1;
    return 0;
}
