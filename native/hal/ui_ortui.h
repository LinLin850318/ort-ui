/* SPDX-License-Identifier: LGPL-3.0-or-later */
#ifndef ORTUI_UI_ORTUI_H
#define ORTUI_UI_ORTUI_H
#include <stdint.h>
typedef struct ui_rect { int32_t left, top, right, bottom; } ui_rect;
typedef struct ui_size { int32_t width, height; } ui_size;
typedef struct ui_region ui_region;
void ui_rect_init(ui_rect *r, int32_t l, int32_t t, int32_t rr, int32_t b);
int32_t ui_rect_width(const ui_rect *r);
int32_t ui_rect_height(const ui_rect *r);
int ui_rect_is_empty(const ui_rect *r);
int ui_rect_contains(const ui_rect *r, int32_t x, int32_t y);
int ui_rect_intersect(const ui_rect *a, const ui_rect *b, ui_rect *out);
ui_size ui_size_make(int32_t w, int32_t h);
ui_region *ui_region_create(void);
void ui_region_destroy(ui_region *r);
void ui_region_clear(ui_region *r);
int ui_region_count(const ui_region *r);
int ui_region_add_rect(ui_region *r, const ui_rect *rc);
int ui_region_union(ui_region *dst, const ui_region *src);
int ui_region_contains(const ui_region *r, int32_t x, int32_t y);
#endif
