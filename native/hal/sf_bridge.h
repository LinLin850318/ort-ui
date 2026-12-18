/* SPDX-License-Identifier: LGPL-3.0-or-later */
#ifndef ORTUI_SF_BRIDGE_H
#define ORTUI_SF_BRIDGE_H
#include <stdint.h>
#include <stddef.h>

/*
 * sf_bridge —— 冒充 SurfaceFlinger 的那一侧
 *
 * 真实系统里，客机应用通过 libgui 找到 "SurfaceFlinger" 这个 binder 服务，
 * 调它的 createSurface / setBuffer / commit 之类。容器里没有那个进程，
 * 所以这里把这个名字注册进 binder broker，把事务翻译成 composer HAL 的调用。
 *
 * 事务码（前 4 字节固定是 code，其余按结构体紧排）：
 *   1  CREATE_LAYER   -> u64 layer
 *   2  DESTROY_LAYER  <- u64 layer
 *   3  SET_BUFFER     <- u64 layer, u64 native_handle 指针
 *   4  SET_FRAME      <- u64 layer, i32 l,t,r,b
 *   5  SET_Z          <- u64 layer, i32 z
 *   6  SET_ALPHA      <- u64 layer, f32 alpha
 *   7  SET_BLEND      <- u64 layer, i32 mode
 *   8  PRESENT        -> i32 status
 *   9  CAPTURE        <- i32 w, i32 h  -> 像素（RGBA8888）
 *  10  DISPLAY_INFO   -> i32 w, i32 h
 */

#define SF_SERVICE_NAME "SurfaceFlinger"

enum {
    SF_OP_CREATE_LAYER = 1,
    SF_OP_DESTROY_LAYER = 2,
    SF_OP_SET_BUFFER = 3,
    SF_OP_SET_FRAME = 4,
    SF_OP_SET_Z = 5,
    SF_OP_SET_ALPHA = 6,
    SF_OP_SET_BLEND = 7,
    SF_OP_PRESENT = 8,
    SF_OP_CAPTURE = 9,
    SF_OP_DISPLAY_INFO = 10,
};

/* 把 "SurfaceFlinger" 注册进 binder broker；poweron 时调一次 */
int sf_bridge_install(int w, int h);
void sf_bridge_uninstall(void);

#endif