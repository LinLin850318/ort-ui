/* SPDX-License-Identifier: GPL-3.0-or-later */
/* AuroraGPU —— Aurora3D 的 GPU 后端：EGL + GLES3 离屏渲染，跑真 GLSL。
 * 手机上有 GPU 时走这里，读回像素后照旧交给 RFB 编码；没有 EGL 就回落到软件光栅。 */
#ifndef AGL_H
#define AGL_H

#include "aurora.h"
#include "a3d.h"

typedef struct agpu agpu;

agpu *agpu_new(int w, int h);
void agpu_free(agpu *g);
int agpu_ok(const agpu *g);
const char *agpu_renderer(const agpu *g);
const char *agpu_error(const agpu *g);

/** 用 vs/fs 的 GLSL 源码画一批三角形；传 NULL 用内置着色器。返回光栅的三角形数。 */
int agpu_draw(agpu *g, const float mvp[16], const a3d_vertex *v, int count,
              const atex *tex, const char *vs, const char *fs);
/** 把离屏颜色读回 asurf（0xAARRGGBB）。 */
int agpu_read(agpu *g, asurf *out);
void agpu_clear(agpu *g, uint32_t color, float depth);

#endif