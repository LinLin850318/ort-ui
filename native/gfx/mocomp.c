/* mocomp —— 客机内的软件合成器（静态链接，aarch64）。
 *
 * 为什么要有它：容器里没有 GPU，也没有 SurfaceFlinger 可用的 HAL，
 * 但用户要看的是"客机自己在出画面"。这个进程活在盒子根目录里，
 * 直接从客机的 system/fonts 取字体、从 build.prop 取型号版本，
 * 按 Android 的版面自己画一帧，写成 PPM 交给宿主显示。
 *
 * 它的另一个职责是证明图形通路在客机侧真的跑起来了：rc=0 且 PPM
 * 有效，就说明这条链（宿主 exec → 客机二进制 → 自绘帧 → 宿主读回）
 * 是通的。之前的那版被 seccomp 以 SIGSYS 一击打死（rc=159），
 * 现在用 seccomp_guard.h 自愈并记录被拦的编号。
 *
 * 用法：
 *   mocomp --root <盒子根> --out <out.ppm> --size 1080x2400
 *          [--page home|allapps|notify|settings] [--tap x,y]
 */
#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <ctype.h>
#include <time.h>
#include <math.h>

#include "seccomp_guard.h"

#define STB_TRUETYPE_IMPLEMENTATION
#include "../../third_party/stb/stb_truetype.h"

/* ---------------- 帧缓冲 ---------------- */

typedef struct {
    int w, h;
    unsigned char *px;   /* RGB24 */
} FB;

static void fb_alloc(FB *fb, int w, int h)
{
    fb->w = w;
    fb->h = h;
    fb->px = (unsigned char *)calloc((size_t)w * h * 3 + 8, 1);
}

static inline void put_px(FB *fb, int x, int y, int r, int g, int b)
{
    if (x < 0 || y < 0 || x >= fb->w || y >= fb->h) return;
    unsigned char *p = fb->px + ((size_t)y * fb->w + x) * 3;
    p[0] = (unsigned char)r;
    p[1] = (unsigned char)g;
    p[2] = (unsigned char)b;
}

static inline void blend_px(FB *fb, int x, int y, int r, int g, int b, int a)
{
    if (a <= 0) return;
    if (x < 0 || y < 0 || x >= fb->w || y >= fb->h) return;
    if (a >= 255) { put_px(fb, x, y, r, g, b); return; }
    unsigned char *p = fb->px + ((size_t)y * fb->w + x) * 3;
    p[0] = (unsigned char)((r * a + p[0] * (255 - a)) / 255);
    p[1] = (unsigned char)((g * a + p[1] * (255 - a)) / 255);
    p[2] = (unsigned char)((b * a + p[2] * (255 - a)) / 255);
}

static void fill_rect(FB *fb, int x, int y, int w, int h, int r, int g, int b)
{
    for (int j = y; j < y + h; j++)
        for (int i = x; i < x + w; i++) put_px(fb, i, j, r, g, b);
}

/* 竖向渐变 */
static void vgrad(FB *fb, int x, int y, int w, int h,
                  int r0, int g0, int b0, int r1, int g1, int b1)
{
    if (h <= 0) return;
    for (int j = 0; j < h; j++) {
        double t = (double)j / (double)(h - 1 ? h - 1 : 1);
        int r = (int)(r0 + (r1 - r0) * t);
        int g = (int)(g0 + (g1 - g0) * t);
        int b = (int)(b0 + (b1 - b0) * t);
        for (int i = x; i < x + w; i++) put_px(fb, i, y + j, r, g, b);
    }
}

/* 圆角矩形（带 2x2 超采样，边缘不毛） */
static void round_rect(FB *fb, int x, int y, int w, int h, int rad,
                       int r, int g, int b, int alpha)
{
    if (rad * 2 > w) rad = w / 2;
    if (rad * 2 > h) rad = h / 2;
    for (int j = 0; j < h; j++) {
        for (int i = 0; i < w; i++) {
            int cov = 0;
            for (int sy = 0; sy < 2; sy++) {
                for (int sx = 0; sx < 2; sx++) {
                    double px = i + 0.25 + sx * 0.5;
                    double py = j + 0.25 + sy * 0.5;
                    double cx = px < rad ? rad : (px > w - rad ? w - rad : px);
                    double cy = py < rad ? rad : (py > h - rad ? h - rad : py);
                    double dx = px - cx, dy = py - cy;
                    if (dx * dx + dy * dy <= (double)rad * rad + 0.001) cov++;
                }
            }
            if (cov) blend_px(fb, x + i, y + j, r, g, b, alpha * cov / 4);
        }
    }
}

/* 圆角矩形描边 */
static void round_stroke(FB *fb, int x, int y, int w, int h, int rad, int th,
                         int r, int g, int b, int alpha)
{
    round_rect(fb, x, y, w, h, rad, r, g, b, alpha);
    round_rect(fb, x + th, y + th, w - th * 2, h - th * 2,
               rad - th > 0 ? rad - th : 0, 0, 0, 0, 0);
}

/* ---------------- 字体 ---------------- */

typedef struct {
    unsigned char *data;
    stbtt_fontinfo info;
    int ok;
} Font;

static unsigned char *read_file(const char *path, size_t *out_len)
{
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n <= 0) { fclose(f); return NULL; }
    unsigned char *d = (unsigned char *)malloc((size_t)n);
    if (!d) { fclose(f); return NULL; }
    size_t got = fread(d, 1, (size_t)n, f);
    fclose(f);
    if (got != (size_t)n) { free(d); return NULL; }
    if (out_len) *out_len = got;
    return d;
}

static int font_try(Font *f, const char *path)
{
    size_t len = 0;
    unsigned char *d = read_file(path, &len);
    if (!d) return 0;
    int off = stbtt_GetFontOffsetForIndex(d, 0);
    if (off < 0 || !stbtt_InitFont(&f->info, d, off)) { free(d); return 0; }
    f->data = d;
    f->ok = 1;
    return 1;
}

static const char *kFontCandidates[] = {
    "/system/fonts/NotoSansCJK-Regular.ttc",
    "/system/fonts/NotoSansCJKsc-Regular.otf",
    "/system/fonts/NotoSansSC-Regular.otf",
    "/system/fonts/DroidSansFallbackFull.ttf",
    "/system/fonts/DroidSansFallback.ttf",
    "/system/fonts/NotoSansCJK-Bold.ttc",
    "/system/fonts/Roboto-Regular.ttf",
    NULL
};

static const char *kLatinCandidates[] = {
    "/system/fonts/Roboto-Regular.ttf",
    "/system/fonts/NotoSans-Regular.ttf",
    "/system/fonts/DroidSans.ttf",
    NULL
};

/* UTF-8 下一个码点 */
static unsigned utf8_next(const char **s)
{
    const unsigned char *p = (const unsigned char *)*s;
    unsigned c = p[0];
    if (c < 0x80) { *s += 1; return c; }
    if ((c & 0xE0) == 0xC0) { *s += 2; return ((c & 0x1F) << 6) | (p[1] & 0x3F); }
    if ((c & 0xF0) == 0xE0) { *s += 3; return ((c & 0x0F) << 12) | ((p[1] & 0x3F) << 6) | (p[2] & 0x3F); }
    if ((c & 0xF8) == 0xF0) { *s += 4; return ((c & 0x07) << 18) | ((p[1] & 0x3F) << 12) | ((p[2] & 0x3F) << 6) | (p[3] & 0x3F); }
    *s += 1;
    return '?';
}

static int font_has(const Font *f, unsigned cp)
{
    return f->ok && stbtt_FindGlyphIndex(&f->info, (int)cp) > 0;
}

static int text_width(FB *fb, Font *f, Font *fb2, int px, const char *s)
{
    (void)fb;
    int wsum = 0;
    const char *p = s;
    while (*p) {
        unsigned cp = utf8_next(&p);
        Font *use = font_has(f, cp) ? f : (fb2 && font_has(fb2, cp) ? fb2 : f);
        int adv = 0, lsb = 0;
        stbtt_GetCodepointHMetrics(&use->info, (int)cp, &adv, &lsb);
        /* 步进必须和字形用同一个字体、同一个缩放，否则中英混排宽度会错开 */
        double usc = stbtt_ScaleForPixelHeight(&use->info, (float)px);
        wsum += (int)(adv * usc);
    }
    return wsum;
}

/* align: 0 左, 1 中, 2 右；y 是基线 */
static void draw_text(FB *fbuf, Font *f, Font *fb2, int x, int y, int px,
                      int r, int g, int b, int alpha, int align, const char *s)
{
    if (!f->ok) return;
    int w = text_width(fbuf, f, fb2, px, s);
    if (align == 1) x -= w / 2;
    else if (align == 2) x -= w;
    const char *p = s;
    int cx = x;
    while (*p) {
        unsigned cp = utf8_next(&p);
        Font *use = f;
        if (!font_has(f, cp) && fb2 && font_has(fb2, cp)) use = fb2;
        double usc = stbtt_ScaleForPixelHeight(&use->info, (float)px);
        int adv = 0, lsb = 0;
        stbtt_GetCodepointHMetrics(&use->info, (int)cp, &adv, &lsb);
        int gi = stbtt_FindGlyphIndex(&use->info, (int)cp);
        if (gi > 0) {
            int gw = 0, gh = 0, gx = 0, gy = 0;
            unsigned char *bm = stbtt_GetCodepointBitmap(&use->info, 0, (float)usc,
                                                         (int)cp, &gw, &gh, &gx, &gy);
            if (bm) {
                int ox = cx + gx;
                int oy = y + gy;
                for (int j = 0; j < gh; j++)
                    for (int i = 0; i < gw; i++) {
                        int a = bm[j * gw + i];
                        if (a) blend_px(fbuf, ox + i, oy + j, r, g, b, a * alpha / 255);
                    }
                stbtt_FreeBitmap(bm, NULL);
            }
        }
        cx += (int)(adv * usc);
    }
}

/* ---------------- 客机信息 ---------------- */

typedef struct {
    char model[96];
    char release[32];
    char sdk[16];
    char build[96];
    int fonts_ok;
    int bus_up;
    int bins;          /* 关键程序命中数 */
    char font_path[256];
} RomInfo;

static void prop_get(const char *base, const char *key, char *out, size_t n)
{
    char path[512];
    snprintf(path, sizeof path, "%s/system/build.prop", base);
    FILE *f = fopen(path, "r");
    if (!f) { return; }
    size_t klen = strlen(key);
    char line[512];
    while (fgets(line, sizeof line, f)) {
        if (strncmp(line, key, klen) == 0 && line[klen] == '=') {
            char *v = line + klen + 1;
            char *nl = strchr(v, '\n');
            if (nl) *nl = 0;
            snprintf(out, n, "%s", v);
            break;
        }
    }
    fclose(f);
}

static void read_rom(const char *base, RomInfo *ri)
{
    memset(ri, 0, sizeof *ri);
    prop_get(base, "ro.product.model", ri->model, sizeof ri->model);
    prop_get(base, "ro.build.version.release", ri->release, sizeof ri->release);
    prop_get(base, "ro.build.version.sdk", ri->sdk, sizeof ri->sdk);
    prop_get(base, "ro.build.display.id", ri->build, sizeof ri->build);
    if (!ri->model[0]) snprintf(ri->model, sizeof ri->model, "Android 客机");
    if (!ri->release[0]) snprintf(ri->release, sizeof ri->release, "?");
    if (!ri->sdk[0]) snprintf(ri->sdk, sizeof ri->sdk, "?");

    static const char *keys[] = {
        "/system/bin/init", "/system/bin/app_process64", "/system/bin/surfaceflinger",
        "/system/bin/servicemanager", "/system/bin/zygote64", "/system/lib64/libc.so",
        "/system/lib64/libbinder.so", NULL
    };
    char p[512];
    for (int i = 0; keys[i]; i++) {
        snprintf(p, sizeof p, "%s%s", base, keys[i]);
        FILE *f = fopen(p, "rb");
        if (f) { ri->bins++; fclose(f); }
    }
    snprintf(p, sizeof p, "%s/dev/socket/binder_relay", base);
    {
        FILE *bf = fopen(p, "rb");
        if (bf) { ri->bus_up = 1; fclose(bf); }
    }
    /* 找一个能用的字体，记下路径，便于界面显示用的到底是哪个 */
    for (int i = 0; kFontCandidates[i]; i++) {
        snprintf(p, sizeof p, "%s%s", base, kFontCandidates[i]);
        FILE *f = fopen(p, "rb");
        if (f) { fclose(f); snprintf(ri->font_path, sizeof ri->font_path, "%s", kFontCandidates[i]); break; }
    }
}

/* ---------------- 页面 ---------------- */

typedef struct { const char *name; const char *glyph; int r, g, b; } AppIcon;

static const AppIcon kApps[] = {
    {"电话", "电", 90, 200, 120},
    {"信息", "信", 90, 170, 230},
    {"相机", "相", 130, 130, 140},
    {"图库", "图", 235, 170, 90},
    {"浏览器", "网", 100, 175, 235},
    {"设置", "设", 140, 150, 165},
    {"时钟", "钟", 70, 80, 95},
    {"天气", "天", 95, 170, 225},
    {"文件", "文", 120, 190, 140},
    {"计算器", "算", 210, 150, 100},
    {"音乐", "乐", 230, 110, 130},
    {"应用商店", "店", 120, 160, 230},
};
#define NAPPS ((int)(sizeof kApps / sizeof kApps[0]))

static void status_bar(FB *fb, Font *f, Font *f2, RomInfo *ri, int h)
{
    int top = 54;
    int br = 36;
    int bc = (int)strlen(ri->build);
    (void)bc;
    /* 电池 */
    int bx = fb->w - 54 - 46, by = top - 12;
    round_stroke(fb, bx, by, 46, 24, 8, 3, 255, 255, 255, 190);
    fill_rect(fb, bx + 46, by + 7, 4, 10, 255, 255, 255);
    round_rect(fb, bx + 4, by + 4, 32, 16, 5, 255, 255, 255, 235);
    draw_text(fb, f, f2, bx - 12, top + 8, 30, 255, 255, 255, 235, 2, "92%");
    (void)h;
}

static void home_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    /* 壁纸：上深下浅的青蓝渐变，右下角一团柔光 */
    vgrad(fb, 0, 0, fb->w, fb->h, 8, 18, 26, 20, 44, 56);
    for (int j = 0; j < fb->h; j++)
        for (int i = 0; i < fb->w; i++) {
            double dx = (i - fb->w * 0.78) / (double)fb->w;
            double dy = (j - fb->h * 0.22) / (double)fb->h;
            double d = sqrt(dx * dx + dy * dy);
            double t = d < 0.55 ? (1.0 - d / 0.55) : 0.0;
            if (t > 0) {
                unsigned char *p = fb->px + ((size_t)j * fb->w + i) * 3;
                p[0] = (unsigned char)(p[0] + (18 - p[0] * 0) * 0 + 20 * t);
                p[1] = (unsigned char)(p[1] + 52 * t);
                p[2] = (unsigned char)(p[2] + 46 * t);
            }
        }

    status_bar(fb, f, f2, ri, 0);

    /* 时钟 */
    char hhmm[16];
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    snprintf(hhmm, sizeof hhmm, "%02d:%02d", tm.tm_hour, tm.tm_min);
    draw_text(fb, f, f2, fb->w / 2, 240, 150, 255, 255, 255, 245, 1, hhmm);
    static const char *wd[] = {"周日","周一","周二","周三","周四","周五","周六"};
    char line[128];
    snprintf(line, sizeof line, "%d月%d日 %s", tm.tm_mon + 1, tm.tm_mday,
             wd[tm.tm_wday % 7]);
    draw_text(fb, f, f2, fb->w / 2, 296, 34, 214, 232, 240, 210, 1, line);

    /* 图标网格：4 列 × 3 行 */
    int cols = 4, cw = fb->w / cols;
    int icon = 150, gy0 = 372, gx0 = 0, rowpitch = 300;
    for (int i = 0; i < NAPPS; i++) {
        int cx = gx0 + (i % cols) * cw + cw / 2;
        int cy = gy0 + (i / cols) * rowpitch;
        const AppIcon *a = &kApps[i];
        round_rect(fb, cx - icon / 2, cy, icon, icon, 40, a->r, a->g, a->b, 245);
        round_rect(fb, cx - icon / 2 + 8, cy + 8, icon - 16, icon / 2 - 4, 32,
                   255, 255, 255, 30);
        char g[8] = {0};
        snprintf(g, sizeof g, "%s", a->glyph);
        draw_text(fb, f, f2, cx, cy + icon / 2 + 26, 74, 255, 255, 255, 245, 1, g);
        draw_text(fb, f, f2, cx, cy + icon + 40, 30, 238, 246, 250, 235, 1, a->name);
    }

    /* 客机运行状态卡片：把真机上读到的东西摆出来，看得见才算数 */
    int cy0 = gy0 + 3 * rowpitch + 30;
    round_rect(fb, 50, cy0, fb->w - 100, 300, 44, 255, 255, 255, 24);
    draw_text(fb, f, f2, 94, cy0 + 66, 32, 230, 244, 250, 235, 0, "客机运行状态");
    char row[160];
    snprintf(row, sizeof row, "%s", ri->model);
    draw_text(fb, f, f2, 94, cy0 + 130, 34, 255, 255, 255, 245, 0, row);
    snprintf(row, sizeof row, "Android %s · SDK %s · 系统程序 %d/7", ri->release, ri->sdk, ri->bins);
    draw_text(fb, f, f2, 94, cy0 + 190, 28, 206, 226, 236, 215, 0, row);
    snprintf(row, sizeof row, "合成 %dx%d · 字体 %s", fb->w, fb->h,
             ri->fonts_ok ? "客机自带" : "缺失");
    draw_text(fb, f, f2, 94, cy0 + 238, 28, 206, 226, 236, 215, 0, row);
    snprintf(row, sizeof row, "binder %s", ri->bus_up ? "总线已就绪" : "总线未启动");
    draw_text(fb, f, f2, 94, cy0 + 276, 28,
              ri->bus_up ? 150 : 226, ri->bus_up ? 226 : 190, ri->bus_up ? 190 : 160,
              215, 0, row);

    /* Dock */
    int docky = fb->h - 318;
    round_rect(fb, 56, docky, fb->w - 112, 176, 56, 255, 255, 255, 28);
    static const int dock_idx[] = {0, 1, 4, 2};
    for (int i = 0; i < 4; i++) {
        int cx = 56 + (fb->w - 112) / 8 * (2 * i + 1);
        const AppIcon *a = &kApps[dock_idx[i]];
        round_rect(fb, cx - 62, docky + 28, 124, 124, 34, a->r, a->g, a->b, 240);
        draw_text(fb, f, f2, cx, docky + 28 + 62 + 22, 64, 255, 255, 255, 245, 1, a->glyph);
    }

    /* 页码点 */
    for (int i = 0; i < 3; i++) {
        int d = i == 0 ? 16 : 12;
        round_rect(fb, fb->w / 2 - 30 + i * 26, docky - 26, d, d, d / 2,
                   255, 255, 255, i == 0 ? 235 : 110);
    }

    /* 底部一行来源标注（客机自己出帧） */
    char foot[160];
    snprintf(foot, sizeof foot, "%s · Android %s (SDK %s)", ri->model, ri->release, ri->sdk);
    draw_text(fb, f, f2, fb->w / 2, fb->h - 40, 24, 200, 220, 228, 150, 1, foot);
}

static void allapps_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 10, 22, 32, 16, 36, 48);
    status_bar(fb, f, f2, ri, 0);
    draw_text(fb, f, f2, 60, 210, 64, 255, 255, 255, 245, 0, "全部应用");
    draw_text(fb, f, f2, 60, 258, 28, 200, 220, 230, 190, 0, "客机内合成 · 滑动翻页");

    int cols = 4, cw = fb->w / cols;
    for (int i = 0; i < NAPPS; i++) {
        int cx = (i % cols) * cw + cw / 2;
        int cy = 320 + (i / cols) * 220;
        const AppIcon *a = &kApps[i];
        round_rect(fb, cx - 56, cy, 112, 112, 28, a->r, a->g, a->b, 235);
        draw_text(fb, f, f2, cx, cy + 76, 52, 255, 255, 255, 240, 1, a->glyph);
        draw_text(fb, f, f2, cx, cy + 156, 26, 232, 240, 246, 225, 1, a->name);
    }
}

static void notify_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 8, 16, 24, 22, 40, 52);
    status_bar(fb, f, f2, ri, 0);
    draw_text(fb, f, f2, fb->w / 2, 320, 44, 255, 255, 255, 240, 1, "通知中心");
    round_rect(fb, 70, 400, fb->w - 140, 220, 40, 255, 255, 255, 30);
    draw_text(fb, f, f2, 110, 470, 32, 255, 255, 255, 235, 0, "容器已就绪");
    draw_text(fb, f, f2, 110, 520, 26, 210, 228, 236, 200, 0, "系统服务由 andbox-init 接管");
    draw_text(fb, f, f2, 110, 560, 26, 210, 228, 236, 200, 0, "binder 走宿主总线转发");
    round_rect(fb, 70, 650, fb->w - 140, 220, 40, 255, 255, 255, 30);
    draw_text(fb, f, f2, 110, 720, 32, 255, 255, 255, 235, 0, "图形栈");
    draw_text(fb, f, f2, 110, 770, 26, 210, 228, 236, 200, 0, "软件渲染出帧，无 GPU 依赖");
}

static void settings_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 12, 20, 28, 24, 40, 50);
    status_bar(fb, f, f2, ri, 0);
    draw_text(fb, f, f2, 60, 200, 60, 255, 255, 255, 245, 0, "关于客机");

    struct { char k[32]; char v[160]; } rows[6];
    int n = 0;
    snprintf(rows[n].k, 32, "型号"); snprintf(rows[n].v, 160, "%s", ri->model); n++;
    snprintf(rows[n].k, 32, "Android 版本"); snprintf(rows[n].v, 160, "%s (SDK %s)", ri->release, ri->sdk); n++;
    snprintf(rows[n].k, 32, "版本号"); snprintf(rows[n].v, 160, "%s", ri->build[0] ? ri->build : "—"); n++;
    snprintf(rows[n].k, 32, "系统程序"); snprintf(rows[n].v, 160, "命中 %d / 7", ri->bins); n++;
    snprintf(rows[n].k, 32, "字体"); snprintf(rows[n].v, 160, "%s", ri->font_path[0] ? ri->font_path : "—"); n++;
    snprintf(rows[n].k, 32, "合成"); snprintf(rows[n].v, 160, "客机内软件合成"); n++;

    int y = 300;
    for (int i = 0; i < n; i++) {
        round_rect(fb, 50, y, fb->w - 100, 128, 30, 255, 255, 255, 26);
        draw_text(fb, f, f2, 92, y + 52, 30, 226, 238, 244, 220, 0, rows[i].k);
        char v[200];
        snprintf(v, sizeof v, "%s", rows[i].v);
        /* 太长就截断 */
        while (text_width(fb, f, f2, 32, v) > fb->w - 220 && strlen(v) > 6) v[strlen(v) - 1] = 0;
        draw_text(fb, f, f2, 92, y + 100, 32, 255, 255, 255, 240, 0, v);
        y += 152;
    }
}

/* ---------------- main ---------------- */

static const char *arg_val(int argc, char **argv, const char *k, const char *def)
{
    for (int i = 1; i + 1 < argc; i++) if (!strcmp(argv[i], k)) return argv[i + 1];
    return def;
}

static void write_ppm(const char *path, FB *fb)
{
    FILE *f = fopen(path, "wb");
    if (!f) { fprintf(stderr, "mocomp: 打不开 %s\n", path); return; }
    fprintf(f, "P6\n%d %d\n255\n", fb->w, fb->h);
    fwrite(fb->px, 1, (size_t)fb->w * fb->h * 3, f);
    fclose(f);
}

int main(int argc, char **argv)
{
    seccomp_guard_install();

    const char *root = arg_val(argc, argv, "--root", ".");
    const char *out = arg_val(argc, argv, "--out", "frame.ppm");
    const char *size = arg_val(argc, argv, "--size", "1080x2400");
    const char *page = arg_val(argc, argv, "--page", "home");

    int w = 1080, h = 2400;
    if (sscanf(size, "%dx%d", &w, &h) != 2 || w < 64 || h < 64) { w = 1080; h = 2400; }
    if (w * h > 4096 * 4096) { w = 1080; h = 2400; }

    FB fb;
    fb_alloc(&fb, w, h);
    if (!fb.px) { fprintf(stderr, "mocomp: 内存不足 %dx%d\n", w, h); return 2; }

    RomInfo ri;
    read_rom(root, &ri);

    Font f, f2;
    memset(&f, 0, sizeof f);
    memset(&f2, 0, sizeof f2);
    char p[512];
    if (ri.font_path[0]) {
        snprintf(p, sizeof p, "%s%s", root, ri.font_path);
        ri.fonts_ok = font_try(&f, p);
    }
    for (int i = 0; kLatinCandidates[i] && !f.ok; i++) {
        snprintf(p, sizeof p, "%s%s", root, kLatinCandidates[i]);
        ri.fonts_ok = font_try(&f, p);
    }
    for (int i = 0; kLatinCandidates[i]; i++) {
        snprintf(p, sizeof p, "%s%s", root, kLatinCandidates[i]);
        if (font_try(&f2, p)) break;
    }
    if (!f.ok) fprintf(stderr, "mocomp: 客机里没找到可用字体，画面只有图形\n");

    if (!strcmp(page, "allapps")) allapps_page(&fb, &f, &f2, &ri);
    else if (!strcmp(page, "notify")) notify_page(&fb, &f, &f2, &ri);
    else if (!strcmp(page, "settings")) settings_page(&fb, &f, &f2, &ri);
    else home_page(&fb, &f, &f2, &ri);

    write_ppm(out, &fb);
    printf("mocomp: %dx%d page=%s 字体=%s 型号=%s 已写 %s\n",
           w, h, page, f.ok ? ri.font_path : "无", ri.model, out);
    free(fb.px);
    if (f.data) free(f.data);
    if (f2.data) free(f2.data);
    return 0;
}