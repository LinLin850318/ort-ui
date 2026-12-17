/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * andgfx —— ORT-UI 容器路线的软件图形底座
 *
 * 作用：在不依赖 host GPU / gfxstream 的前提下，给客机用户态提供一个
 * 可用的 EGL + GLES2 表面，渲染结果写回 /dev/graphics/fb0（RGB565 + ANDFB01 头），
 * 由 SurfaceFlinger 侧代理 / 界面层取走显示。
 *
 * 设计取舍：这里实现的是「软件光栅 + 常用 ES2 子集」，不是完整一致性实现。
 * 目标是把「有画面」这条链路跑通，命令集覆盖合成器常用的 blit / 纯色 / 纹理四边形。
 */
#ifndef ANDGFX_H
#define ANDGFX_H

#include <stdint.h>
#include <stddef.h>

typedef struct AgSurface {
    int w, h;
    uint32_t *px;      /* RGBA8888，内存行序自顶向下 */
    int stride;        /* 像素为单位 */
} AgSurface;

AgSurface *ag_surface_new(int w, int h);
void ag_surface_free(AgSurface *s);
void ag_surface_clear(AgSurface *s, uint32_t rgba);

/* 把表面推给 fb：优先 $ORTUI_FB，其次 /dev/graphics/fb0，再退 $TMPDIR/andfb0 */
int ag_present(AgSurface *s);

/* 注入一个点击到 $ORTUI_TOUCH / $ORTUI_INPUT 指向的 input 设备（struct input_event 序列） */
int ag_tap(int x, int y);

/* 供客机侧查询：当前软件后端的尺寸 */
void ag_query_size(int *w, int *h);

#endif