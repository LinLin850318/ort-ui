/* SPDX-License-Identifier: GPL-3.0-or-later */
/* libui 几何替代层自检：Rect 宽高/包含/相交 + Region 添加/并/命中/清空 */
#include <stdio.h>
#include <string.h>
#include "ui_ortui.h"

int main(void)
{
    int ok = 1;
    ui_rect a, b, out;
    ui_rect_init(&a, 0, 0, 100, 50);
    ui_rect_init(&b, 80, 30, 200, 120);
    printf("[ui] rect %dx%d empty=%d\n", ui_rect_width(&a), ui_rect_height(&a), ui_rect_is_empty(&a));
    if (ui_rect_width(&a) != 100 || ui_rect_height(&a) != 50) ok = 0;
    if (!ui_rect_contains(&a, 99, 49) || ui_rect_contains(&a, 100, 49)) ok = 0;
    int hit = ui_rect_intersect(&a, &b, &out);
    printf("[ui] intersect=%d -> (%d,%d)-(%d,%d)\n", hit, out.left, out.top, out.right, out.bottom);
    if (!hit || out.left != 80 || out.top != 30 || out.right != 100 || out.bottom != 50) ok = 0;

    ui_region *r = ui_region_create();
    ui_region_add_rect(r, &a);
    ui_region *r2 = ui_region_create();
    ui_rect c; ui_rect_init(&c, 200, 200, 260, 240);
    ui_region_add_rect(r2, &c);
    ui_region_union(r, r2);
    printf("[ui] region count=%d contains(90,40)=%d contains(210,220)=%d contains(150,150)=%d\n",
           ui_region_count(r), ui_region_contains(r, 90, 40), ui_region_contains(r, 210, 220),
           ui_region_contains(r, 150, 150));
    if (ui_region_count(r) != 2 || !ui_region_contains(r, 90, 40) || !ui_region_contains(r, 210, 220) ||
        ui_region_contains(r, 150, 150)) ok = 0;
    ui_size s = ui_size_make(32, 16);
    if (s.width != 32 || s.height != 16) ok = 0;
    ui_region_clear(r);
    if (ui_region_count(r) != 0) ok = 0;
    ui_region_destroy(r); ui_region_destroy(r2);
    printf("[ui] %s\n", ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
