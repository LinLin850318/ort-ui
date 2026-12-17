/* SPDX-License-Identifier: GPL-3.0-or-later */
/* GLSL 子集 / TGSI 文本 → Aurora ISA 编译器。 */
#ifndef AGSL_H
#define AGSL_H

#include "a3d.h"

/** 编译 GLSL 子集；fragment=1 编片元。失败返回 -1，原因在 out->error。 */
int agsl_compile(const char *src, int fragment, aprog *out);

/** 编译 TGSI 文本（virgl 提交的着色器）：MOV/MUL/ADD/SUB/DP3/DP4/NRM/MAX/MIN/TEX。 */
int agsl_compile_tgsi(const char *src, int fragment, aprog *out);

#endif