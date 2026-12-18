/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef ORTUI_GFXSTREAM_PROTO_H
#define ORTUI_GFXSTREAM_PROTO_H
#include <stdint.h>
#include <stddef.h>

/*
 * ORT-UI 的 gfxstream 兼容命令流（ASG 子集）
 *
 * 真实 gfxstream 是 guest 里录命令、host 上重放（Vulkan/GL 后端）。容器路线里
 * 没有独立 host 进程，所以 host 端就是本进程内的软件 GL 后端：命令流按同样的
 * 「opcode + 变长负载」组织，guest 侧录、这里解，语义一一对应。
 *
 * 帧格式：u32 magic('ASG1') 之后是一串 [u32 op][u32 len][payload len bytes]。
 */
#define ASG_MAGIC 0x31475341u /* 'ASG1' */

enum {
    OP_SET_WINDOW_SIZE = 1,   /* i32 w, i32 h */
    OP_CREATE_CONTEXT  = 2,   /* i32 version (2 = GLES2) */
    OP_CREATE_SURFACE  = 3,   /* i32 w, i32 h */
    OP_MAKE_CURRENT    = 4,   /* - */
    OP_UPLOAD_TEXTURE  = 5,   /* i32 id, i32 w, i32 h, RGBA8 bytes */
    OP_SET_SHADERS     = 6,   /* i32 vsLen, vs, i32 fsLen, fs */
    OP_DRAW_QUAD       = 7,   /* f32 x0,y0,x1,y1, u32 color, u32 texId(0=无) */
    OP_SWAP            = 8,   /* - */
    OP_SIMPLE_STRING   = 9,   /* i32 len, utf8（"gl-version"/"host-features" 之类，直接忽略） */
    OP_FINISH          = 10,  /* - */
    OP_CLEAR           = 11,  /* u32 颜色 0xAARRGGBB（glClearColor + glClear 的录制） */
};

/* 编码 helper：给 guest 侧 / 测试用 */
size_t asg_begin(uint8_t *buf, size_t cap);
size_t asg_put(uint8_t *buf, size_t cap, size_t off, uint32_t op, const void *payload, uint32_t len);

#endif