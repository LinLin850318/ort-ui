/* SPDX-License-Identifier: GPL-3.0-or-later */
/* mocomp —— 客机内的软件合成器（静态链接，aarch64）。
 *
 * 活在盒子根目录里：从客机的 system/fonts 取字体、从 build.prop 取型号版本，
 * 按 Android 的版面自己画一帧，写成 PPM 交给宿主显示。
 *
 * 三种用法：
 *   1) 出桌面：  mocomp --root <r> --out f.ppm [--page home|allapps|notify|settings]
 *   2) 判定点击：mocomp --root <r> --click 540,500
 *      这一下落在哪个图标上由客机进程按真实坐标算，stdout 打 HIT:<key>:<名字>
 *   3) 合成窗口：mocomp --root <r> --out f.ppm --window win.ppm --title 计算器
 *      把另一个客机进程（gapp）画出来的窗口贴到桌面上，加标题栏和返回键
 *
 * 点击不是贴图：命中在这算，窗口内容由 gapp 真画，这里只做合成。
 */
#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <ctype.h>
#include <time.h>
#include <sys/stat.h>
#include <sys/types.h>

#include "seccomp_guard.h"
#include "../gfx/gfxkit.h"

/* 版面参数：点击判定和绘制必须共用这一套 */
#define GRID_COLS   4
#define ICON        150
#define GRID_Y0     372
#define ROW_PITCH   300
#define CARD_H      300
#define DOCK_H      176
#define WIN_X       54
#define WIN_Y       280

typedef struct { const char *key; const char *name; const char *glyph; int r, g, b; } AppIcon;

static const AppIcon kApps[] = {
    {"phone",    "电话",    "电",  90, 200, 120},
    {"sms",      "信息",    "信",  90, 170, 230},
    {"camera",   "相机",    "相", 130, 130, 140},
    {"gallery",  "图库",    "图", 235, 170,  90},
    {"browser",  "浏览器",  "网", 100, 175, 235},
    {"settings", "设置",    "设", 140, 150, 165},
    {"clock",    "时钟",    "钟",  70,  80,  95},
    {"weather",  "天气",    "天",  95, 170, 225},
    {"files",    "文件",    "文", 120, 190, 140},
    {"calc",     "计算器",  "算", 210, 150, 100},
    {"music",    "音乐",    "乐", 230, 110, 130},
    {"store",    "应用商店", "店", 120, 160, 230},
};
#define NAPPS ((int)(sizeof kApps / sizeof kApps[0]))

static int cell_x(int i, int w)
{
    int cw = w / GRID_COLS;
    return (i % GRID_COLS) * cw + cw / 2;
}

static int cell_y(int i)
{
    return GRID_Y0 + (i / GRID_COLS) * ROW_PITCH;
}

/* ---------------- 客机信息 ---------------- */

typedef struct {
    char model[96];
    char release[32];
    char sdk[16];
    char build[96];
    int fonts_ok;
    int bus_up;
    int bins;
    char font_path[256];
    int quick[4];
} RomInfo;

static void prop_get(const char *base, const char *key, char *out, size_t n)
{
    char path[512];
    snprintf(path, sizeof path, "%s/system/build.prop", base);
    FILE *f = fopen(path, "r");
    if (!f) return;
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
    static const char *fcand[] = {
        "/system/fonts/DroidSansFallbackFull.ttf",
        "/system/fonts/NotoSansCJK-Regular.ttc",
        "/system/fonts/NotoSansCJKsc-Regular.otf",
        "/system/fonts/NotoSansSC-Regular.otf",
        "/system/fonts/DroidSansFallback.ttf",
        "/system/fonts/Roboto-Regular.ttf", NULL
    };
    for (int i = 0; fcand[i]; i++) {
        snprintf(p, sizeof p, "%s%s", base, fcand[i]);
        FILE *f = fopen(p, "rb");
        if (f) { fclose(f); snprintf(ri->font_path, sizeof ri->font_path, "%s", fcand[i]); break; }
    }
    for (int i = 0; i < 4; i++) {
        char qp[512], val[16];
        snprintf(qp, sizeof qp, "%s/data/local/tmp/quick%d", base, i);
        ri->quick[i] = i < 2 ? 1 : 0;   /* WLAN/蓝牙默认开，深色/护眼默认关 */
        FILE *qf = fopen(qp, "r");
        if (qf) {
            if (fgets(val, sizeof val, qf)) ri->quick[i] = atoi(val);
            fclose(qf);
        }
    }
}

/* ---------------- 版面 ---------------- */

static void status_bar(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    int top = 54;
    int bx = fb->w - 54 - 46, by = top - 12;
    round_stroke(fb, bx, by, 46, 24, 8, 3, 255, 255, 255, 190);
    fill_rect(fb, bx + 46, by + 7, 4, 10, 255, 255, 255);
    round_rect(fb, bx + 4, by + 4, 32, 16, 5, 255, 255, 255, 235);
    draw_text(fb, f, f2, bx - 12, top + 8, 30, 255, 255, 255, 235, 2, "92%");
    (void)ri;
}

/* 整帧压暗：弹出面板/菜单时让底下的桌面退到后面 */
static void darken(FB *fb, int keep_pct)
{
    size_t n = (size_t)fb->w * fb->h;
    for (size_t i = 0; i < n; i++) {
        unsigned char *q = fb->px + i * 3;
        q[0] = (unsigned char)(q[0] * keep_pct / 255);
        q[1] = (unsigned char)(q[1] * keep_pct / 255);
        q[2] = (unsigned char)(q[2] * keep_pct / 255);
    }
}

static void wallpaper(FB *fb)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 8, 18, 26, 20, 44, 56);
    for (int j = 0; j < fb->h; j++)
        for (int i = 0; i < fb->w; i++) {
            double dx = (i - fb->w * 0.78) / (double)fb->w;
            double dy = (j - fb->h * 0.22) / (double)fb->h;
            double d = sqrt(dx * dx + dy * dy);
            double t = d < 0.55 ? (1.0 - d / 0.55) : 0.0;
            if (t > 0) {
                unsigned char *p = fb->px + ((size_t)j * fb->w + i) * 3;
                p[0] = (unsigned char)(p[0] + 20 * t);
                p[1] = (unsigned char)(p[1] + 52 * t);
                p[2] = (unsigned char)(p[2] + 46 * t);
            }
        }
}

static void home_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    wallpaper(fb);
    status_bar(fb, f, f2, ri);

    char hhmm[16];
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    snprintf(hhmm, sizeof hhmm, "%02d:%02d", tm.tm_hour, tm.tm_min);
    draw_text(fb, f, f2, fb->w / 2, 240, 150, 255, 255, 255, 245, 1, hhmm);
    static const char *wd[] = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
    char line[128];
    snprintf(line, sizeof line, "%d月%d日 %s", tm.tm_mon + 1, tm.tm_mday, wd[tm.tm_wday % 7]);
    draw_text(fb, f, f2, fb->w / 2, 296, 34, 214, 232, 240, 210, 1, line);

    for (int i = 0; i < NAPPS; i++) {
        int cx = cell_x(i, fb->w);
        int cy = cell_y(i);
        const AppIcon *a = &kApps[i];
        round_rect(fb, cx - ICON / 2, cy, ICON, ICON, 40, a->r, a->g, a->b, 245);
        round_rect(fb, cx - ICON / 2 + 8, cy + 8, ICON - 16, ICON / 2 - 4, 32,
                   255, 255, 255, 30);
        draw_text(fb, f, f2, cx, cy + ICON / 2 + 26, 74, 255, 255, 255, 245, 1, a->glyph);
        draw_text(fb, f, f2, cx, cy + ICON + 40, 30, 238, 246, 250, 235, 1, a->name);
    }

    int cy0 = cell_y(NAPPS - 1) + ROW_PITCH - 90;
    round_rect(fb, 50, cy0, fb->w - 100, CARD_H, 44, 255, 255, 255, 24);
    draw_text(fb, f, f2, 94, cy0 + 60, 32, 230, 244, 250, 235, 0, "客机运行状态");
    draw_text(fb, f, f2, 94, cy0 + 122, 34, 255, 255, 255, 245, 0, ri->model);
    char row[200];
    snprintf(row, sizeof row, "Android %s · SDK %s · 系统程序 %d/7", ri->release, ri->sdk, ri->bins);
    draw_text(fb, f, f2, 94, cy0 + 180, 28, 206, 226, 236, 215, 0, row);
    snprintf(row, sizeof row, "合成 %dx%d · 字体 %s", fb->w, fb->h, ri->fonts_ok ? "客机自带" : "缺失");
    draw_text(fb, f, f2, 94, cy0 + 228, 28, 206, 226, 236, 215, 0, row);
    snprintf(row, sizeof row, "binder %s · 点图标开应用", ri->bus_up ? "总线已就绪" : "总线未启动");
    draw_text(fb, f, f2, 94, cy0 + 272, 28,
              ri->bus_up ? 150 : 226, ri->bus_up ? 226 : 190, ri->bus_up ? 190 : 160, 215, 0, row);

    int docky = fb->h - 318;
    round_rect(fb, 56, docky, fb->w - 112, DOCK_H, 56, 255, 255, 255, 28);
    static const int dock_idx[] = {0, 1, 4, 2};
    for (int i = 0; i < 4; i++) {
        int cx = 56 + (fb->w - 112) / 8 * (2 * i + 1);
        const AppIcon *a = &kApps[dock_idx[i]];
        round_rect(fb, cx - 62, docky + 28, 124, 124, 34, a->r, a->g, a->b, 240);
        draw_text(fb, f, f2, cx, docky + 28 + 62 + 22, 64, 255, 255, 255, 245, 1, a->glyph);
    }
    for (int i = 0; i < 3; i++) {
        int d = i == 0 ? 16 : 12;
        round_rect(fb, fb->w / 2 - 30 + i * 26, docky - 26, d, d, d / 2,
                   255, 255, 255, i == 0 ? 235 : 110);
    }
    char foot[200];
    snprintf(foot, sizeof foot, "%s · Android %s (SDK %s)", ri->model, ri->release, ri->sdk);
    draw_text(fb, f, f2, fb->w / 2, fb->h - 40, 24, 200, 220, 228, 150, 1, foot);
}

static void allapps_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 10, 22, 32, 16, 36, 48);
    status_bar(fb, f, f2, ri);
    draw_text(fb, f, f2, 60, 210, 64, 255, 255, 255, 245, 0, "全部应用");
    draw_text(fb, f, f2, 60, 258, 28, 200, 220, 230, 190, 0, "点图标直接开客机应用");
    int cw = fb->w / GRID_COLS;
    for (int i = 0; i < NAPPS; i++) {
        int cx = (i % GRID_COLS) * cw + cw / 2;
        int cy = 320 + (i / GRID_COLS) * 220;
        const AppIcon *a = &kApps[i];
        round_rect(fb, cx - 56, cy, 112, 112, 28, a->r, a->g, a->b, 235);
        draw_text(fb, f, f2, cx, cy + 76, 52, 255, 255, 255, 240, 1, a->glyph);
        draw_text(fb, f, f2, cx, cy + 156, 26, 232, 240, 246, 225, 1, a->name);
    }
}

static void notify_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 8, 16, 24, 22, 40, 52);
    status_bar(fb, f, f2, ri);
    draw_text(fb, f, f2, fb->w / 2, 320, 44, 255, 255, 255, 240, 1, "通知中心");
    round_rect(fb, 70, 400, fb->w - 140, 220, 40, 255, 255, 255, 30);
    draw_text(fb, f, f2, 110, 466, 32, 255, 255, 255, 235, 0, "容器已就绪");
    draw_text(fb, f, f2, 110, 516, 26, 210, 228, 236, 200, 0, "系统服务由 andbox-init 接管");
    draw_text(fb, f, f2, 110, 556, 26, 210, 228, 236, 200, 0, "binder 走宿主总线转发");
    round_rect(fb, 70, 650, fb->w - 140, 220, 40, 255, 255, 255, 30);
    draw_text(fb, f, f2, 110, 716, 32, 255, 255, 255, 235, 0, "图形栈");
    draw_text(fb, f, f2, 110, 766, 26, 210, 228, 236, 200, 0, "软件渲染出帧，无 GPU 依赖");
    draw_text(fb, f, f2, 110, 806, 26, 210, 228, 236, 200, 0, "点击由客机进程自己判定");
}

static void settings_page(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 12, 20, 28, 24, 40, 50);
    status_bar(fb, f, f2, ri);
    draw_text(fb, f, f2, 60, 200, 60, 255, 255, 255, 245, 0, "关于客机");

    struct { char k[32]; char v[200]; } rows[6];
    int n = 0;
    snprintf(rows[n].k, 32, "型号"); snprintf(rows[n].v, 200, "%s", ri->model); n++;
    snprintf(rows[n].k, 32, "Android 版本"); snprintf(rows[n].v, 200, "%s (SDK %s)", ri->release, ri->sdk); n++;
    snprintf(rows[n].k, 32, "版本号"); snprintf(rows[n].v, 200, "%s", ri->build[0] ? ri->build : "—"); n++;
    snprintf(rows[n].k, 32, "系统程序"); snprintf(rows[n].v, 200, "命中 %d / 7", ri->bins); n++;
    snprintf(rows[n].k, 32, "字体"); snprintf(rows[n].v, 200, "%s", ri->font_path[0] ? ri->font_path : "—"); n++;
    snprintf(rows[n].k, 32, "合成"); snprintf(rows[n].v, 200, "客机内软件合成"); n++;

    int y = 300;
    for (int i = 0; i < n; i++) {
        round_rect(fb, 50, y, fb->w - 100, 128, 30, 255, 255, 255, 26);
        draw_text(fb, f, f2, 92, y + 52, 30, 226, 238, 244, 220, 0, rows[i].k);
        char v[210];
        snprintf(v, sizeof v, "%s", rows[i].v);
        while (text_width(fb, f, f2, 32, v) > fb->w - 220 && strlen(v) > 6) v[strlen(v) - 1] = 0;
        draw_text(fb, f, f2, 92, y + 100, 32, 255, 255, 255, 240, 0, v);
        y += 152;
    }
}

/* ---------------- 窗口合成 ---------------- */

/* ---------------- 通知下拉 ---------------- */

#define PANEL_H 1180
#define PANEL_QN 4

static const char *kQuick[PANEL_QN] = {"WLAN", "蓝牙", "深色", "护眼"};

/* 面板开合与快捷开关状态都落在盒子里，宿主只负责把点击转过来 */
static void panel_paint(FB *fb, Font *f, Font *f2, RomInfo *ri)
{
    /* 桌面压暗，再盖一层从顶部拉下来的面板 */
    darken(fb, 190);
    int pw = fb->w - 40, px = 20, ph = PANEL_H;
    vgrad(fb, px, 0, pw, ph, 16, 28, 38, 26, 46, 58);
    round_rect(fb, px, ph - 90, pw, 90, 44, 26, 46, 58, 255);
    round_stroke(fb, px, 0, pw, ph, 0, 0, 0, 0, 0, 0);

    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    static const char *wd[] = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
    char big[64];
    snprintf(big, sizeof big, "%02d:%02d", tm.tm_hour, tm.tm_min);
    draw_text(fb, f, f2, fb->w / 2, 190, 110, 255, 255, 255, 245, 1, big);
    snprintf(big, sizeof big, "%d月%d日 %s", tm.tm_mon + 1, tm.tm_mday, wd[tm.tm_wday % 7]);
    draw_text(fb, f, f2, fb->w / 2, 256, 32, 206, 226, 236, 210, 1, big);

    for (int i = 0; i < PANEL_QN; i++) {
        int cw = (pw - 80) / PANEL_QN;
        int bx = px + 40 + i * cw;
        int on = ri->quick[i];
        round_rect(fb, bx, 340, cw - 20, 150, 40,
                   on ? 74 : 46, on ? 196 : 62, on ? 210 : 76, on ? 245 : 220);
        draw_text(fb, f, f2, bx + (cw - 20) / 2, 420, 34,
                  22, 32, 40, on ? 250 : 210, 1, kQuick[i]);
    }

    round_rect(fb, px + 40, 560, pw - 80, 250, 40, 255, 255, 255, 28);
    draw_text(fb, f, f2, px + 84, 626, 32, 255, 255, 255, 240, 0, "容器已就绪");
    draw_text(fb, f, f2, px + 84, 676, 26, 208, 226, 236, 205, 0,
              "andbox-init 已接管系统程序，binder 走宿主总线");
    draw_text(fb, f, f2, px + 84, 716, 26, 208, 226, 236, 205, 0,
              "当前窗口：应用进程由 mocomp 合成");
    char foot[64];
    snprintf(foot, sizeof foot, "客机运行中 · %d 个系统程序", ri->bins);
    draw_text(fb, f, f2, px + 84, 762, 24, 160, 190, 208, 180, 0, foot);

    round_rect(fb, px + 40, 840, pw - 80, 230, 40, 255, 255, 255, 28);
    draw_text(fb, f, f2, px + 84, 906, 32, 255, 255, 255, 240, 0, "图形栈");
    draw_text(fb, f, f2, px + 84, 956, 26, 208, 226, 236, 205, 0,
              "软件渲染出帧，不依赖 GPU / EGL");
    draw_text(fb, f, f2, px + 84, 996, 26, 208, 226, 236, 205, 0,
              "点击命中全部由客机进程判定");

    round_rect(fb, fb->w / 2 - 80, ph - 56, 160, 14, 7, 255, 255, 255, 90);
    (void)ri;
}

/* 快捷开关矩形，点击判定与绘制共用一套几何 */
static void quick_box(int w, int i, int *bx, int *bw)
{
    int pw = w - 40, cw = (pw - 80) / PANEL_QN;
    *bx = 20 + 40 + i * cw;
    *bw = cw - 20;
}

static int quick_hit(int w, int x, int y)
{
    if (y < 340 || y > 490) return -1;
    for (int i = 0; i < PANEL_QN; i++) {
        int bx, bw;
        quick_box(w, i, &bx, &bw);
        if (x >= bx && x <= bx + bw) return i;
    }
    return -1;
}

/* ---------------- 长按菜单 ---------------- */

#define MENU_W_INSET 90
#define MENU_Y 760
#define MENU_ROWH 108

static void menu_geom(int w, int h, int *mx, int *mw, int *my, int *mh)
{
    *mx = MENU_W_INSET;
    *mw = w - MENU_W_INSET * 2;
    *mh = 250 + MENU_ROWH * 3 + 40;
    *my = (h - *mh) / 2;          /* 竖着居中，别吊在半空 */
    if (*my < 200) *my = 200;
}

static void menu_paint(FB *fb, Font *f, Font *f2, const AppIcon *a)
{
    darken(fb, 186);
    int mx, mw, my, mh;
    menu_geom(fb->w, fb->h, &mx, &mw, &my, &mh);
    round_rect(fb, mx, my, mw, mh, 48, 30, 44, 56, 250);
    round_stroke(fb, mx, my, mw, mh, 48, 2, 255, 255, 255, 30);
    round_rect(fb, mx + 48, my + 44, 108, 108, 30, a->r, a->g, a->b, 245);
    draw_text(fb, f, f2, mx + 102, my + 44 + 74, 56, 255, 255, 255, 245, 1, a->glyph);
    draw_text(fb, f, f2, mx + 186, my + 106, 40, 255, 255, 255, 240, 0, a->name);
    char sub[96];
    snprintf(sub, sizeof sub, "客机应用 · %s", a->key);
    draw_text(fb, f, f2, mx + 186, my + 156, 24, 190, 210, 220, 190, 0, sub);

    static const char *items[3] = {"打开", "应用信息", "取消"};
    for (int i = 0; i < 3; i++) {
        int y = my + 210 + i * MENU_ROWH;
        int hot = i == 0;
        round_rect(fb, mx + 40, y, mw - 80, MENU_ROWH - 20, 28,
                   hot ? 60 : 40, hot ? 150 : 54, hot ? 190 : 68, hot ? 235 : 200);
        draw_text(fb, f, f2, mx + mw / 2, y + 62, 34,
                  240, 248, 252, hot ? 250 : 225, 1, items[i]);
    }
}

static int menu_item_hit(int w, int h, int x, int y)
{
    int mx, mw, my, mh;
    menu_geom(w, h, &mx, &mw, &my, &mh);
    if (x < mx || x > mx + mw) return -2;   /* 点菜单外 */
    for (int i = 0; i < 3; i++) {
        int yy = my + 210 + i * MENU_ROWH;
        if (y >= yy && y <= yy + MENU_ROWH - 20) return i;
    }
    return -2;
}

static void composite_window(FB *fb, Font *f, Font *f2, const FB *win, const char *title)
{
    int ww = fb->w - WIN_X * 2;
    int wh = fb->h - WIN_Y - 360;
    if (ww <= 0 || wh <= 0) return;

    for (int i = 0; i < fb->w * fb->h; i++) {
        fb->px[i * 3 + 0] = (unsigned char)(fb->px[i * 3 + 0] * 45 / 100);
        fb->px[i * 3 + 1] = (unsigned char)(fb->px[i * 3 + 1] * 45 / 100);
        fb->px[i * 3 + 2] = (unsigned char)(fb->px[i * 3 + 2] * 45 / 100);
    }
    round_rect(fb, WIN_X - 6, WIN_Y + 10, ww + 12, wh + 12, 46, 0, 0, 0, 90);
    round_rect(fb, WIN_X, WIN_Y - 84, ww, 96, 40, 22, 40, 52, 250);
    fill_rect(fb, WIN_X, WIN_Y - 14, ww, 16, 22, 40, 52);
    draw_text(fb, f, f2, WIN_X + 34, WIN_Y - 24, 34, 226, 240, 246, 240, 0,
              title && title[0] ? title : "应用");
    round_rect(fb, WIN_X + ww - 132, WIN_Y - 78, 108, 62, 22, 255, 255, 255, 34);
    draw_text(fb, f, f2, WIN_X + ww - 78, WIN_Y - 34, 30, 226, 240, 246, 235, 1, "返回");

    int rad = 40;
    for (int j = 0; j < wh && j < win->h; j++) {
        for (int i = 0; i < ww && i < win->w; i++) {
            int cov = 255;
            if (j < rad || j > wh - rad || i < rad || i > ww - rad) {
                int k = 0;
                for (int sy = 0; sy < 2; sy++)
                    for (int sx = 0; sx < 2; sx++) {
                        double qx = i + 0.25 + sx * 0.5, qy = j + 0.25 + sy * 0.5;
                        double ex = qx < rad ? rad : (qx > ww - rad ? ww - rad : qx);
                        double ey = qy < rad ? rad : (qy > wh - rad ? wh - rad : qy);
                        double ddx = qx - ex, ddy = qy - ey;
                        if (ddx * ddx + ddy * ddy <= (double)rad * rad + 0.001) k++;
                    }
                cov = k * 255 / 4;
            }
            const unsigned char *s = win->px + ((size_t)j * win->w + i) * 3;
            blend_px(fb, WIN_X + i, WIN_Y + j, s[0], s[1], s[2], cov);
        }
    }
}

/* ---------------- 点击判定 ---------------- */

static const AppIcon *hit_icon(int w, int h, int x, int y)
{
    for (int i = 0; i < NAPPS; i++) {
        int cx = cell_x(i, w);
        int cy = cell_y(i);
        if (x >= cx - ICON / 2 - 14 && x <= cx + ICON / 2 + 14 &&
            y >= cy - 12 && y <= cy + ICON + 58) return &kApps[i];
    }
    int docky = h - 318;
    for (int i = 0; i < 4; i++) {
        int cx = 56 + (w - 112) / 8 * (2 * i + 1);
        if (x >= cx - 66 && x <= cx + 66 && y >= docky + 24 && y <= docky + 156) {
            static const int dock_idx[] = {0, 1, 4, 2};
            return &kApps[dock_idx[i]];
        }
    }
    return NULL;
}

/* ---------------- main ---------------- */

static const char *arg_val(int argc, char **argv, const char *k, const char *def)
{
    for (int i = 1; i + 1 < argc; i++) if (!strcmp(argv[i], k)) return argv[i + 1];
    return def;
}

static void mkdir_p(const char *path)
{
    char tmp[512];
    snprintf(tmp, sizeof tmp, "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') { *p = 0; mkdir(tmp, 0777); *p = '/'; }
    }
    mkdir(tmp, 0777);
}

static void read_state(const char *root, const char *name, char *out, size_t n)
{
    out[0] = 0;
    char p[512];
    snprintf(p, sizeof p, "%s/data/local/tmp/%s", root, name);
    FILE *f = fopen(p, "r");
    if (!f) return;
    if (fgets(out, (int)n, f)) {
        size_t l = strlen(out);
        while (l && (out[l - 1] == '\n' || out[l - 1] == '\r')) out[--l] = 0;
    }
    fclose(f);
}

static void write_state(const char *root, const char *name, const char *val)
{
    char p[512];
    snprintf(p, sizeof p, "%s/data/local/tmp", root);
    mkdir_p(p);
    snprintf(p, sizeof p, "%s/data/local/tmp/%s", root, name);
    FILE *f = fopen(p, "w");
    if (!f) return;
    fprintf(f, "%s\n", val ? val : "");
    fclose(f);
}

static void remember_app(const char *root, const char *key) { write_state(root, "current_app", key); }

static const AppIcon *find_app(const char *key)
{
    for (int i = 0; i < NAPPS; i++)
        if (!strcmp(kApps[i].key, key)) return &kApps[i];
    return NULL;
}

static const char *name_of(const char *key)
{
    for (int i = 0; i < NAPPS; i++)
        if (!strcmp(kApps[i].key, key)) return kApps[i].name;
    return key;
}

int main(int argc, char **argv)
{
    seccomp_guard_install();

    const char *root = arg_val(argc, argv, "--root", ".");
    const char *out = arg_val(argc, argv, "--out", "frame.ppm");
    const char *size = arg_val(argc, argv, "--size", "1080x2400");
    const char *page = arg_val(argc, argv, "--page", "home");
    const char *click = arg_val(argc, argv, "--click", NULL);
    const char *winpath = arg_val(argc, argv, "--window", NULL);
    const char *title = arg_val(argc, argv, "--title", NULL);
    const char *fontov = arg_val(argc, argv, "--font", NULL);
    const char *longpress = arg_val(argc, argv, "--longpress", NULL);
    const char *panel_arg = arg_val(argc, argv, "--panel", NULL);

    int w = 1080, h = 2400;
    if (sscanf(size, "%dx%d", &w, &h) != 2 || w < 64 || h < 64) { w = 1080; h = 2400; }
    if ((long)w * h > 4096L * 4096L) { w = 1080; h = 2400; }

    /* 长按：只判图标，命中就把菜单状态写进盒子，宿主再出一帧 */
    if (longpress) {
        int lx = 0, ly = 0;
        if (sscanf(longpress, "%d,%d", &lx, &ly) == 2) {
            const AppIcon *a = hit_icon(w, h, lx, ly);
            if (a) {
                write_state(root, "menu_key", a->key);
                printf("HIT:menu:%s:%s\n", a->key, a->name);
            } else {
                printf("HIT::\n");
            }
        }
        return 0;
    }

    /* 只判定点击：不出帧，把命中结果打给宿主，由宿主去起对应的客机应用 */
    if (click) {
        int cx = 0, cy = 0;
        if (sscanf(click, "%d,%d", &cx, &cy) == 2) {
            char mk[64], pn[64];
            read_state(root, "menu_key", mk, sizeof mk);
            if (mk[0]) {
                int it = menu_item_hit(w, h, cx, cy);
                write_state(root, "menu_key", "");
                if (it == 0) { write_state(root, "current_app", mk); printf("HIT:%s:%s\n", mk, name_of(mk)); }
                else if (it == 1) printf("HIT:info:%s\n", mk);
                else printf("HIT:back:\n");
                return 0;
            }
            read_state(root, "panel", pn, sizeof pn);
            if (pn[0]) {
                int qi = quick_hit(w, cx, cy);
                if (qi >= 0) {
                    char qname[32], v[16];
                    snprintf(qname, sizeof qname, "quick%d", qi);
                    read_state(root, qname, v, sizeof v);
                    if (!v[0]) snprintf(v, sizeof v, "0");
                    write_state(root, qname, atoi(v) ? "0" : "1");
                    printf("HIT:toggle:%d\n", qi);
                } else {
                    write_state(root, "panel", "");
                    printf("HIT:back:\n");
                }
                return 0;
            }
            /* 状态栏那一条：下拉通知中心 */
            if (cy < 110) {
                write_state(root, "panel", "notify");
                printf("HIT:notify:\n");
                return 0;
            }
            /* 已经开了窗口时，先按窗口的坐标系判：标题栏→返回，
             * 内容区→把窗口内坐标交给应用进程自己去解释。 */
            char cur[64];
            read_state(root, "current_app", cur, sizeof cur);
            if (cur[0]) {
                int ww = w - WIN_X * 2;
                int wh = h - WIN_Y - 360;
                int in_title = cy >= WIN_Y - 96 && cy <= WIN_Y + 40;
                int in_body = cy > WIN_Y && cy <= WIN_Y + wh && cx >= WIN_X && cx <= WIN_X + ww;
                if (in_title && cx >= WIN_X + ww - 140) {
                    remember_app(root, "");
                    printf("HIT:back:\n");
                    return 0;
                }
                if (in_body) {
                    printf("HIT:win:%d,%d\n", cx - WIN_X, cy - WIN_Y);
                    return 0;
                }
                if (!in_title && !in_body) {
                    /* 点窗口外的图标 = 直接切到那个应用 */
                    const AppIcon *b = hit_icon(w, h, cx, cy);
                    remember_app(root, "");
                    if (b) printf("HIT:%s:%s\n", b->key, b->name);
                    else printf("HIT:back:\n");
                    return 0;
                }
            }
            const AppIcon *a = hit_icon(w, h, cx, cy);
            if (a) {
                remember_app(root, a->key);
                printf("HIT:%s:%s\n", a->key, a->name);
            } else {
                remember_app(root, "");
                printf("HIT::\n");
            }
        }
        return 0;
    }

    FB fb;
    fb_alloc(&fb, w, h);
    if (!fb.px) { fprintf(stderr, "mocomp: 内存不足 %dx%d\n", w, h); return 2; }

    RomInfo ri;
    read_rom(root, &ri);

    Font f, f2;
    memset(&f, 0, sizeof f);
    memset(&f2, 0, sizeof f2);
    char p[512];
    if (fontov && fontov[0]) ri.fonts_ok = font_try(&f, fontov);
    if (!f.ok && ri.font_path[0]) {
        snprintf(p, sizeof p, "%s%s", root, ri.font_path);
        ri.fonts_ok = font_try(&f, p);
    }
    static const char *latin[] = {
        "/system/fonts/Roboto-Regular.ttf", "/system/fonts/NotoSans-Regular.ttf",
        "/system/fonts/DroidSans.ttf", "/system/fonts/LatinSans.ttf", NULL
    };
    for (int i = 0; latin[i] && !f.ok; i++) {
        snprintf(p, sizeof p, "%s%s", root, latin[i]);
        ri.fonts_ok = font_try(&f, p);
    }
    for (int i = 0; latin[i]; i++) {
        snprintf(p, sizeof p, "%s%s", root, latin[i]);
        if (font_try(&f2, p)) break;
    }
    if (!f.ok) fprintf(stderr, "mocomp: 客机里没有可用字体，画面只有图形\n");

    if (!strcmp(page, "allapps")) allapps_page(&fb, &f, &f2, &ri);
    else if (!strcmp(page, "notify")) notify_page(&fb, &f, &f2, &ri);
    else if (!strcmp(page, "settings")) settings_page(&fb, &f, &f2, &ri);
    else home_page(&fb, &f, &f2, &ri);

    if (winpath) {
        FB win;
        memset(&win, 0, sizeof win);
        if (read_ppm(winpath, &win) == 0) {
            composite_window(&fb, &f, &f2, &win, title);
            printf("mocomp: 已合成窗口 %dx%d\n", win.w, win.h);
            free(win.px);
        } else {
            fprintf(stderr, "mocomp: 窗口帧读不出来 %s\n", winpath);
        }
    }

    /* 长按菜单：状态在盒子里，谁都能读到，不必宿主记 */
    {
        char mk[64];
        read_state(root, "menu_key", mk, sizeof mk);
        const AppIcon *ma = mk[0] ? find_app(mk) : NULL;
        if (ma) menu_paint(&fb, &f, &f2, ma);
    }

    /* 通知中心：从顶部拉下来的一层，盖在桌面（和应用窗口）之上 */
    {
        char pn[64];
        read_state(root, "panel", pn, sizeof pn);
        int show = (panel_arg && !strcmp(panel_arg, "notify")) || pn[0];
        if (show) panel_paint(&fb, &f, &f2, &ri);
    }

    write_ppm(out, &fb);
    printf("mocomp: %dx%d page=%s 字体=%s 型号=%s\n", w, h, page,
           f.ok ? "ok" : "无", ri.model);
    free(fb.px);
    if (f.data) free(f.data);
    if (f2.data) free(f2.data);
    return 0;
}