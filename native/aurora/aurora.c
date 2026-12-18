/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Aurora 渲染实现：软件光栅、alpha 合成、仿射采样 + RFB 3.8 服务端。 */
#define _GNU_SOURCE
#include "aurora.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <math.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

asurf *asurf_new(int w, int h)
{
    asurf *s = calloc(1, sizeof(*s));
    if (!s) return NULL;
    s->w = w; s->h = h; s->stride = w;
    s->px = calloc((size_t)w * h, 4);
    if (!s->px) { free(s); return NULL; }
    s->clip_x = 0; s->clip_y = 0; s->clip_w = w; s->clip_h = h;
    return s;
}

void asurf_free(asurf *s)
{
    if (!s) return;
    free(s->px);
    free(s);
}

void asurf_clip(asurf *s, int x, int y, int w, int h)
{
    int x1 = x > s->clip_x ? x : s->clip_x;
    int y1 = y > s->clip_y ? y : s->clip_y;
    int x2 = (x + w) < (s->clip_x + s->clip_w) ? (x + w) : (s->clip_x + s->clip_w);
    int y2 = (y + h) < (s->clip_y + s->clip_h) ? (y + h) : (s->clip_y + s->clip_h);
    if (x2 < x1) x2 = x1;
    if (y2 < y1) y2 = y1;
    s->clip_x = x1; s->clip_y = y1; s->clip_w = x2 - x1; s->clip_h = y2 - y1;
}

void asurf_clip_reset(asurf *s)
{
    s->clip_x = 0; s->clip_y = 0; s->clip_w = s->w; s->clip_h = s->h;
}

/* src-over，8 位 alpha，整数运算避免浮点抖动 */
static inline uint32_t blend(uint32_t dst, uint32_t src)
{
    uint32_t sa = src >> 24;
    if (sa == 255) return src;
    if (sa == 0) return dst;
    uint32_t ia = 255 - sa;
    uint32_t r = ((src >> 16 & 0xff) * sa + (dst >> 16 & 0xff) * ia) / 255;
    uint32_t g = ((src >> 8 & 0xff) * sa + (dst >> 8 & 0xff) * ia) / 255;
    uint32_t b = ((src & 0xff) * sa + (dst & 0xff) * ia) / 255;
    return 0xff000000u | (r << 16) | (g << 8) | b;
}

void a_clear(asurf *s, uint32_t color)
{
    for (int y = 0; y < s->h; y++)
        for (int x = 0; x < s->w; x++) s->px[y * s->stride + x] = color;
}

void a_fill(asurf *s, int x, int y, int w, int h, uint32_t color)
{
    int x0 = x < s->clip_x ? s->clip_x : x;
    int y0 = y < s->clip_y ? s->clip_y : y;
    int x1 = x + w; int y1 = y + h;
    if (x1 > s->clip_x + s->clip_w) x1 = s->clip_x + s->clip_w;
    if (y1 > s->clip_y + s->clip_h) y1 = s->clip_y + s->clip_h;
    for (int yy = y0; yy < y1; yy++) {
        uint32_t *row = s->px + (size_t)yy * s->stride;
        for (int xx = x0; xx < x1; xx++) row[xx] = blend(row[xx], color);
    }
}

void a_fill_round(asurf *s, int x, int y, int w, int h, int radius, uint32_t color)
{
    if (radius <= 0) { a_fill(s, x, y, w, h, color); return; }
    if (radius * 2 > w) radius = w / 2;
    if (radius * 2 > h) radius = h / 2;
    a_fill(s, x + radius, y, w - 2 * radius, h, color);
    a_fill(s, x, y + radius, radius, h - 2 * radius, color);
    a_fill(s, x + w - radius, y + radius, radius, h - 2 * radius, color);
    /* 四角：逐行按圆弧求覆盖宽度，台阶只有 1px，不会出现明显的方块缺口 */
    int r2 = radius * radius;
    for (int i = 0; i < radius; i++) {
        int dyc = radius - i;
        int dxc = (int)sqrt((double)(r2 - dyc * dyc));
        if (dxc > radius) dxc = radius;
        a_fill(s, x + radius - dxc, y + i, dxc, 1, color);
        a_fill(s, x + w - radius, y + i, dxc, 1, color);
        a_fill(s, x + radius - dxc, y + h - 1 - i, dxc, 1, color);
        a_fill(s, x + w - radius, y + h - 1 - i, dxc, 1, color);
    }
}

void a_line(asurf *s, int x0, int y0, int x1, int y1, uint32_t color)
{
    int dx = abs(x1 - x0), sx = x0 < x1 ? 1 : -1;
    int dy = -abs(y1 - y0), sy = y0 < y1 ? 1 : -1;
    int err = dx + dy;
    for (;;) {
        a_fill(s, x0, y0, 1, 1, color);
        if (x0 == x1 && y0 == y1) break;
        int e2 = 2 * err;
        if (e2 >= dy) { err += dy; x0 += sx; }
        if (e2 <= dx) { err += dx; y0 += sy; }
    }
}

void a_circle(asurf *s, int cx, int cy, int r, uint32_t color)
{
    for (int dy = -r; dy <= r; dy++) {
        int dx = (int)(0.5 + sqrt((double)(r * r - dy * dy)));
        a_fill(s, cx - dx, cy + dy, dx * 2 + 1, 1, color);
    }
}

void a_gradient(asurf *s, int x, int y, int w, int h, uint32_t top, uint32_t bottom)
{
    acolor c0 = ac(top), c1 = ac(bottom);
    for (int yy = 0; yy < h; yy++) {
        int t = h > 1 ? yy * 255 / (h - 1) : 0;
        acolor c;
        c.a = 255;
        c.r = (uint8_t)(c0.r + (c1.r - c0.r) * t / 255);
        c.g = (uint8_t)(c0.g + (c1.g - c0.g) * t / 255);
        c.b = (uint8_t)(c0.b + (c1.b - c0.b) * t / 255);
        a_fill(s, x, y + yy, w, 1, argb(c));
    }
}

void a_blit(asurf *dst, const asurf *src, int dx, int dy, uint8_t alpha)
{
    for (int y = 0; y < src->h; y++) {
        int ty = dy + y;
        if (ty < dst->clip_y || ty >= dst->clip_y + dst->clip_h) continue;
        for (int x = 0; x < src->w; x++) {
            int tx = dx + x;
            if (tx < dst->clip_x || tx >= dst->clip_x + dst->clip_w) continue;
            uint32_t p = src->px[y * src->stride + x];
            if (alpha != 255) {
                acolor c = ac(p);
                c.a = (uint8_t)((uint32_t)c.a * alpha / 255);
                p = argb(c);
            }
            dst->px[(size_t)ty * dst->stride + tx] = blend(dst->px[(size_t)ty * dst->stride + tx], p);
        }
    }
}

/* 双线性缩放：纹理在卡片/图标缩放时不糊成一格一格的色块 */
void a_blit_scaled(asurf *dst, const asurf *src, int dx, int dy, int dw, int dh, uint8_t alpha)
{
    if (dw <= 0 || dh <= 0 || src->w <= 0 || src->h <= 0) return;
    for (int y = 0; y < dh; y++) {
        int ty = dy + y;
        if (ty < dst->clip_y || ty >= dst->clip_y + dst->clip_h) continue;
        float sy = (y + 0.5f) * src->h / dh - 0.5f;
        int y0 = (int)floorf(sy < 0 ? 0 : sy);
        int y1 = y0 + 1 < src->h ? y0 + 1 : src->h - 1;
        float fy = sy - y0;
        if (fy < 0) fy = 0;
        for (int x = 0; x < dw; x++) {
            int tx = dx + x;
            if (tx < dst->clip_x || tx >= dst->clip_x + dst->clip_w) continue;
            float sx = (x + 0.5f) * src->w / dw - 0.5f;
            int x0 = (int)floorf(sx < 0 ? 0 : sx);
            int x1 = x0 + 1 < src->w ? x0 + 1 : src->w - 1;
            float fx = sx - x0;
            if (fx < 0) fx = 0;
            uint32_t p00 = src->px[y0 * src->stride + x0], p10 = src->px[y0 * src->stride + x1];
            uint32_t p01 = src->px[y1 * src->stride + x0], p11 = src->px[y1 * src->stride + x1];
            uint32_t out = 0xff000000u;
            for (int sh = 0; sh <= 16; sh += 8) {
                float v = ((p00 >> sh & 0xff) * (1 - fx) + (p10 >> sh & 0xff) * fx) * (1 - fy) +
                          ((p01 >> sh & 0xff) * (1 - fx) + (p11 >> sh & 0xff) * fx) * fy;
                out |= ((uint32_t)(v + 0.5f) & 0xff) << sh;
            }
            if (alpha != 255) {
                acolor c = ac(out);
                c.a = (uint8_t)((uint32_t)c.a * alpha / 255);
                out = argb(c);
            }
            dst->px[(size_t)ty * dst->stride + tx] = blend(dst->px[(size_t)ty * dst->stride + tx], out);
        }
    }
}

/* m 是 2x3 仿射：[a b tx; c d ty]，把 src 映射到 dst（逆映射采样） */
void a_blit_affine(asurf *dst, const asurf *src, const float m[6], uint8_t alpha)
{
    float a = m[0], b = m[1], tx = m[2], c = m[3], d = m[4], ty = m[5];
    float det = a * d - b * c;
    if (det == 0) return;
    float inv = 1.0f / det;

    float xs[4] = { 0, (float)src->w, 0, (float)src->w };
    float ys[4] = { 0, 0, (float)src->h, (float)src->h };
    float minx = 1e9f, maxx = -1e9f, miny = 1e9f, maxy = -1e9f;
    for (int i = 0; i < 4; i++) {
        float px = a * xs[i] + b * ys[i] + tx;
        float py = c * xs[i] + d * ys[i] + ty;
        if (px < minx) minx = px;
        if (px > maxx) maxx = px;
        if (py < miny) miny = py;
        if (py > maxy) maxy = py;
    }
    int x0 = (int)minx - 1, x1 = (int)maxx + 1;
    int y0 = (int)miny - 1, y1 = (int)maxy + 1;
    for (int y = y0; y <= y1; y++) {
        if (y < dst->clip_y || y >= dst->clip_y + dst->clip_h) continue;
        for (int x = x0; x <= x1; x++) {
            if (x < dst->clip_x || x >= dst->clip_x + dst->clip_w) continue;
            float u = (d * (x - tx) - b * (y - ty)) * inv;
            float v = (-c * (x - tx) + a * (y - ty)) * inv;
            if (u < 0 || v < 0 || u > src->w - 1 || v > src->h - 1) continue;
            int iu = (int)(u + 0.5f), iv = (int)(v + 0.5f);
            if (iu >= src->w) iu = src->w - 1;
            if (iv >= src->h) iv = src->h - 1;
            uint32_t p = src->px[iv * src->stride + iu];
            if (alpha != 255) {
                acolor cc = ac(p);
                cc.a = (uint8_t)((uint32_t)cc.a * alpha / 255);
                p = argb(cc);
            }
            dst->px[(size_t)y * dst->stride + x] =
                blend(dst->px[(size_t)y * dst->stride + x], p);
        }
    }
}

/* ---------------- RFB 3.8 ---------------- */

#define VNC_MAX_CLIENTS 4

typedef struct {
    int fd;
    int state;              /* 0=等版本 1=等安全类型 2=等 ClientInit 3=就绪 */
    int64_t rx, ry; int rw, rh;
    int has_req;
    uint8_t buf[64];
    size_t need, got;
} vclient;

struct vnc_server {
    int listen_fd;
    int port;
    asurf *fb;
    vclient cl[VNC_MAX_CLIENTS];
    int last_err;
};

static const char *g_vnc_err = "";

const char *vnc_last_error(void) { return g_vnc_err; }

static void put16(uint8_t *p, uint32_t v) { p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)v; }
static void put32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16); p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v;
}
static uint32_t get16(const uint8_t *p) { return ((uint32_t)p[0] << 8) | p[1]; }
static uint32_t get32(const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

static int send_all(int fd, const void *buf, size_t len)
{
    const uint8_t *p = buf;
    while (len) {
        ssize_t n = send(fd, p, len, MSG_NOSIGNAL);
        if (n <= 0) {
            if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

vnc_server *vnc_start(int port, asurf *fb)
{
    vnc_server *v = calloc(1, sizeof(*v));
    if (!v) return NULL;
    v->fb = fb;
    v->port = port;
    for (int i = 0; i < VNC_MAX_CLIENTS; i++) v->cl[i].fd = -1;
    v->listen_fd = socket(AF_INET, SOCK_STREAM, 0);
    if (v->listen_fd < 0) { g_vnc_err = strerror(errno); free(v); return NULL; }
    int one = 1;
    setsockopt(v->listen_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);   /* 只在本机回环：手机端 127.0.0.1 */
    a.sin_port = htons((uint16_t)port);
    if (bind(v->listen_fd, (struct sockaddr *)&a, sizeof(a)) < 0 ||
        listen(v->listen_fd, 4) < 0) {
        g_vnc_err = strerror(errno);
        close(v->listen_fd);
        free(v);
        return NULL;
    }
    fcntl(v->listen_fd, F_SETFL, O_NONBLOCK);
    return v;
}

int vnc_clients(vnc_server *v)
{
    int n = 0;
    for (int i = 0; i < VNC_MAX_CLIENTS; i++) if (v->cl[i].fd >= 0) n++;
    return n;
}

static void client_close(vnc_server *v, vclient *c)
{
    (void)v;
    if (c->fd >= 0) close(c->fd);
    c->fd = -1;
    c->state = 0;
    c->has_req = 0;
    c->got = 0;
}

static void send_fb(vnc_server *v, vclient *c)
{
    int x = c->has_req ? (int)c->rx : 0;
    int y = c->has_req ? (int)c->ry : 0;
    int w = c->has_req ? c->rw : v->fb->w;
    int h = c->has_req ? c->rh : v->fb->h;
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x + w > v->fb->w) w = v->fb->w - x;
    if (y + h > v->fb->h) h = v->fb->h - y;
    if (w <= 0 || h <= 0) { c->has_req = 0; return; }

    uint8_t hdr[16];
    hdr[0] = 0; hdr[1] = 0;
    put16(hdr + 2, 1);            /* 一个矩形 */
    put16(hdr + 4, (uint32_t)x);
    put16(hdr + 6, (uint32_t)y);
    put16(hdr + 8, (uint32_t)w);
    put16(hdr + 10, (uint32_t)h);
    put32(hdr + 12, 0);           /* Raw */
    if (send_all(c->fd, hdr, sizeof(hdr)) < 0) { client_close(v, c); return; }

    size_t row = (size_t)w * 4;
    uint8_t *line = malloc(row);
    if (!line) { client_close(v, c); return; }
    for (int yy = 0; yy < h; yy++) {
        const uint32_t *src = v->fb->px + (size_t)(y + yy) * v->fb->stride + x;
        for (int xx = 0; xx < w; xx++) {
            uint32_t p = src[xx];
            line[xx * 4 + 0] = (uint8_t)(p & 0xff);
            line[xx * 4 + 1] = (uint8_t)(p >> 8 & 0xff);
            line[xx * 4 + 2] = (uint8_t)(p >> 16 & 0xff);
            line[xx * 4 + 3] = 0;
        }
        if (send_all(c->fd, line, row) < 0) { free(line); client_close(v, c); return; }
    }
    free(line);
    c->has_req = 0;
}

/* 读够 need 字节；返回 1 完成，0 还没到，-1 断了 */
static int read_exact(vclient *c, uint8_t *dst, size_t need)
{
    while (c->got < need) {
        ssize_t n = recv(c->fd, dst + c->got, need - c->got, 0);
        if (n == 0) return -1;
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) return 0;
            return -1;
        }
        c->got += (size_t)n;
    }
    c->got = 0;
    return 1;
}

static int handshake(vnc_server *v, vclient *c)
{
    uint8_t buf[64];
    if (c->state == 0) {
        /* RFB：服务端先报版本，不能等客户端，否则双方对着等 */
        static const char ver[] = "RFB 003.008\n";
        if (send_all(c->fd, ver, 12) < 0) return -1;
        c->state = 1;
    }
    if (c->state == 1) {
        if (read_exact(c, buf, 12) != 1) return 0;   /* 客户端版本 */
        uint8_t sec[2] = { 1, 1 };                   /* 1 种：None */
        if (send_all(c->fd, sec, 2) < 0) return -1;
        c->state = 2;
    }
    if (c->state == 2) {
        if (read_exact(c, buf, 1) != 1) return 0;    /* 客户端选的安全类型 */
        uint8_t ok[4] = { 0, 0, 0, 0 };
        if (send_all(c->fd, ok, 4) < 0) return -1;
        c->state = 3;
    }
    if (c->state == 3) {
        if (read_exact(c, buf, 1) != 1) return 0;    /* ClientInit.shared */
        uint8_t init[24];
        put16(init, (uint32_t)v->fb->w);
        put16(init + 2, (uint32_t)v->fb->h);
        init[4] = 32; init[5] = 24; init[6] = 0; init[7] = 1;
        put16(init + 8, 255); put16(init + 10, 255); put16(init + 12, 255);
        init[14] = 16; init[15] = 8; init[16] = 0;
        init[17] = init[18] = init[19] = 0;
        const char *name = "Aurora";
        put32(init + 20, (uint32_t)strlen(name));
        if (send_all(c->fd, init, 24) < 0) return -1;
        if (send_all(c->fd, name, strlen(name)) < 0) return -1;
        c->state = 4;
        return 1;
    }
    return 1;
}

void vnc_pump(vnc_server *v, int timeout_ms)
{
    if (!v) return;
    struct pollfd pfd[VNC_MAX_CLIENTS + 1];
    int n = 0;
    pfd[n].fd = v->listen_fd;
    pfd[n].events = POLLIN;
    n++;
    for (int i = 0; i < VNC_MAX_CLIENTS; i++) {
        if (v->cl[i].fd >= 0) {
            pfd[n].fd = v->cl[i].fd;
            pfd[n].events = POLLIN;
            n++;
        }
    }
    if (poll(pfd, (nfds_t)n, timeout_ms) <= 0) return;

    if (pfd[0].revents & POLLIN) {
        int fd = accept(v->listen_fd, NULL, NULL);
        if (fd >= 0) {
            for (int i = 0; i < VNC_MAX_CLIENTS; i++) {
                if (v->cl[i].fd < 0) {
                    v->cl[i].fd = fd;
                    v->cl[i].state = 0;
                    v->cl[i].got = 0;
                    v->cl[i].has_req = 0;
                    int one = 1;
                    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
                    fcntl(fd, F_SETFL, O_NONBLOCK);
                    break;
                }
            }
        }
    }

    for (int i = 0; i < VNC_MAX_CLIENTS; i++) {
        vclient *c = &v->cl[i];
        if (c->fd < 0) continue;
        if (c->state < 4) {
            int r = handshake(v, c);
            if (r < 0) client_close(v, c);
            continue;
        }
        uint8_t t;
        ssize_t rn = recv(c->fd, &t, 1, 0);
        if (rn == 0) { client_close(v, c); continue; }
        if (rn < 0) {
            if (errno != EAGAIN && errno != EWOULDBLOCK) client_close(v, c);
            continue;
        }
        uint8_t rest[24];
        if (t == 0) {                       /* SetPixelFormat */
            if (read_exact(c, rest, 19) != 1) { if (c->got == 0 && errno) {} }
        } else if (t == 2) {                /* SetEncodings */
            if (read_exact(c, rest, 3) != 1) continue;
            uint32_t cnt = get16(rest + 1);
            uint8_t tmp[4];
            for (uint32_t k = 0; k < cnt; k++) {
                if (read_exact(c, tmp, 4) != 1) break;
            }
        } else if (t == 3) {                /* FramebufferUpdateRequest */
            if (read_exact(c, rest, 9) != 1) continue;
            c->has_req = 1;
            c->ry = get16(rest + 1);
            c->rx = get16(rest + 3);
            c->rw = (int)get16(rest + 5);
            c->rh = (int)get16(rest + 7);
            send_fb(v, c);
        } else if (t == 4) {                /* KeyEvent */
            if (read_exact(c, rest, 7) != 1) continue;
        } else if (t == 5) {                /* PointerEvent */
            if (read_exact(c, rest, 5) != 1) continue;
        } else if (t == 6) {                /* ClientCutText */
            if (read_exact(c, rest, 7) != 1) continue;
            uint32_t len = get32(rest + 3);
            uint8_t skip[256];
            while (len) {
                size_t chunk = len < sizeof(skip) ? len : sizeof(skip);
                if (read_exact(c, skip, chunk) != 1) break;
                len -= (uint32_t)chunk;
            }
        }
    }
}

void vnc_dirty(vnc_server *v, int x, int y, int w, int h)
{
    (void)x; (void)y; (void)w; (void)h;
    if (!v) return;
    for (int i = 0; i < VNC_MAX_CLIENTS; i++) {
        vclient *c = &v->cl[i];
        if (c->fd >= 0 && c->state >= 4 && c->has_req) send_fb(v, c);
    }
}

void vnc_stop(vnc_server *v)
{
    if (!v) return;
    for (int i = 0; i < VNC_MAX_CLIENTS; i++) client_close(v, &v->cl[i]);
    close(v->listen_fd);
    free(v);
}
