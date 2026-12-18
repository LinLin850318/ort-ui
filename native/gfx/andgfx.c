/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "andgfx.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <time.h>

static int g_w = 1080, g_h = 2400;
static int g_inited = 0;

static void pick_size(void)
{
    if (g_inited) return;
    g_inited = 1;
    const char *sz = getenv("ORTUI_FB_SIZE");
    if (sz) {
        int w = 0, h = 0;
        if (sscanf(sz, "%dx%d", &w, &h) == 2 && w > 0 && h > 0) { g_w = w; g_h = h; }
    }
}

void ag_query_size(int *w, int *h)
{
    pick_size();
    if (w) *w = g_w;
    if (h) *h = g_h;
}

AgSurface *ag_surface_new(int w, int h)
{
    pick_size();
    if (w <= 0) w = g_w;
    if (h <= 0) h = g_h;
    AgSurface *s = (AgSurface *)calloc(1, sizeof(*s));
    if (!s) return NULL;
    s->w = w; s->h = h; s->stride = w;
    s->px = (uint32_t *)calloc((size_t)w * h, 4);
    if (!s->px) { free(s); return NULL; }
    return s;
}

void ag_surface_free(AgSurface *s)
{
    if (!s) return;
    free(s->px);
    free(s);
}

void ag_surface_clear(AgSurface *s, uint32_t rgba)
{
    if (!s || !s->px) return;
    size_t n = (size_t)s->w * s->h;
    for (size_t i = 0; i < n; i++) s->px[i] = rgba;
}

static int open_fb(void)
{
    const char *env = getenv("ORTUI_FB");
    if (env && *env) {
        int fd = open(env, O_WRONLY | O_CREAT | O_TRUNC, 0666);
        if (fd >= 0) return fd;
    }
    int fd = open("/dev/graphics/fb0", O_WRONLY);
    if (fd >= 0) return fd;
    const char *tmp = getenv("TMPDIR");
    char buf[512];
    snprintf(buf, sizeof(buf), "%s/andfb0", tmp && *tmp ? tmp : "/data/local/tmp");
    return open(buf, O_WRONLY | O_CREAT | O_TRUNC, 0666);
}

int ag_present(AgSurface *s)
{
    if (!s || !s->px) return -1;
    int fd = open_fb();
    if (fd < 0) return -1;

    char hdr[16];
    int hn = snprintf(hdr, sizeof(hdr), "ANDFB01\n");
    if (write(fd, hdr, (size_t)hn) != hn) { close(fd); return -1; }

    /* RGB565 打包，块写，避免多次 syscall */
    size_t rows = 64;
    uint16_t *line = (uint16_t *)malloc(sizeof(uint16_t) * (size_t)s->w * rows);
    if (!line) { close(fd); return -1; }
    int ok = 0;
    for (int y = 0; y < s->h; y += (int)rows) {
        int n = (s->h - y) < (int)rows ? (s->h - y) : (int)rows;
        size_t o = 0;
        for (int r = 0; r < n; r++) {
            const uint32_t *src = s->px + (size_t)(y + r) * s->stride;
            for (int x = 0; x < s->w; x++) {
                uint32_t p = src[x];
                /* 内部布局 0xAABBGGRR：R 在低字节，按 RGB565 重排 */
                uint16_t v = (uint16_t)(((p >> 3) & 0x1F) << 11 |
                                        ((p >> 10) & 0x3F) << 5 |
                                        ((p >> 19) & 0x1F));
                line[o++] = v;
            }
        }
        if (write(fd, line, o * 2) != (ssize_t)(o * 2)) { free(line); close(fd); return -1; }
        ok++;
    }
    free(line);
    close(fd);
    return ok > 0 ? 0 : -1;
}

/* ---------------- 输入注入 ---------------- */

struct input_event_s {
    int64_t sec, usec;
    uint16_t type, code;
    int32_t value;
};

static int open_touch(void)
{
    const char *env = getenv("ORTUI_TOUCH");
    if (env && *env) {
        int fd = open(env, O_WRONLY | O_CREAT | O_APPEND, 0666);
        if (fd >= 0) return fd;
    }
    return -1;
}

static void emit(int fd, uint16_t type, uint16_t code, int32_t value)
{
    struct input_event_s ev;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    ev.sec = ts.tv_sec; ev.usec = ts.tv_nsec / 1000;
    ev.type = type; ev.code = code; ev.value = value;
    (void)!write(fd, &ev, sizeof(ev));
}

int ag_tap(int x, int y)
{
    int fd = open_touch();
    if (fd < 0) return -1;
    const uint16_t EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    const uint16_t ABS_X = 0, ABS_Y = 1;
    const uint16_t ABS_MT_SLOT = 0x2f, ABS_MT_TRACKING_ID = 0x39,
                   ABS_MT_POSITION_X = 0x35, ABS_MT_POSITION_Y = 0x36;
    const uint16_t BTN_TOUCH = 0x14a;

    /* 单点触控（老驱动路径） */
    emit(fd, EV_ABS, ABS_X, x);
    emit(fd, EV_ABS, ABS_Y, y);
    emit(fd, EV_KEY, BTN_TOUCH, 1);
    emit(fd, EV_SYN, 0, 0);
    /* 多点协议 B（新驱动路径） */
    emit(fd, EV_ABS, ABS_MT_SLOT, 0);
    emit(fd, EV_ABS, ABS_MT_TRACKING_ID, 1);
    emit(fd, EV_ABS, ABS_MT_POSITION_X, x);
    emit(fd, EV_ABS, ABS_MT_POSITION_Y, y);
    emit(fd, EV_SYN, 0, 0);
    /* 抬起 */
    emit(fd, EV_ABS, ABS_MT_TRACKING_ID, -1);
    emit(fd, EV_KEY, BTN_TOUCH, 0);
    emit(fd, EV_SYN, 0, 0);
    close(fd);
    return 0;
}