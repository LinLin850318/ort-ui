/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora —— 自研图形渲染系统：软件光栅 + 合成 + RFB(VNC) 输出。
 * 供 Venus 引擎与 QEMU 之外的整机路径共用：客机 virtio-gpu 提交的帧在这里合成，
 * 手机端用现成的 RFB 客户端连 127.0.0.1:590x 就能看到画面。 */
#ifndef AURORA_H
#define AURORA_H

#include <stdint.h>

typedef struct {
    int w, h, stride;
    uint32_t *px;          /* 0xAARRGGBB，行优先 */
    int clip_x, clip_y, clip_w, clip_h;
} asurf;

typedef struct {
    uint8_t r, g, b, a;
} acolor;

static inline acolor ac(uint32_t argb)
{
    acolor c;
    c.a = (uint8_t)(argb >> 24);
    c.r = (uint8_t)(argb >> 16);
    c.g = (uint8_t)(argb >> 8);
    c.b = (uint8_t)argb;
    return c;
}
static inline uint32_t argb(acolor c)
{
    return ((uint32_t)c.a << 24) | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | c.b;
}

asurf *asurf_new(int w, int h);
void asurf_free(asurf *s);
void asurf_clip(asurf *s, int x, int y, int w, int h);
void asurf_clip_reset(asurf *s);

void a_clear(asurf *s, uint32_t color);
void a_fill(asurf *s, int x, int y, int w, int h, uint32_t color);
void a_fill_round(asurf *s, int x, int y, int w, int h, int radius, uint32_t color);
void a_line(asurf *s, int x0, int y0, int x1, int y1, uint32_t color);
void a_circle(asurf *s, int cx, int cy, int r, uint32_t color);
void a_gradient(asurf *s, int x, int y, int w, int h, uint32_t top, uint32_t bottom);
void a_blit(asurf *dst, const asurf *src, int dx, int dy, uint8_t alpha);
void a_blit_scaled(asurf *dst, const asurf *src, int dx, int dy, int dw, int dh, uint8_t alpha);
void a_blit_affine(asurf *dst, const asurf *src, const float m[6], uint8_t alpha);

/* RFB 3.8 服务端 */
typedef struct vnc_server vnc_server;
vnc_server *vnc_start(int port, asurf *fb);
void vnc_dirty(vnc_server *v, int x, int y, int w, int h);
void vnc_pump(vnc_server *v, int timeout_ms);
int vnc_clients(vnc_server *v);
void vnc_stop(vnc_server *v);
const char *vnc_last_error(void);

#endif
