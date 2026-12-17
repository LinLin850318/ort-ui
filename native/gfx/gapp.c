/* SPDX-License-Identifier: GPL-3.0-or-later */
/* gapp —— 客机里的应用进程（静态链接，aarch64）。
 *
 * 桌面上的图标点下去，宿主就把这个程序拉起来跑一次：它在客机根目录里
 * 读数据、算东西、把自己的窗口画成 PPM，再由 mocomp 合成到桌面上。
 * 所以"点图标"是真的起了一个进程，而不是换一张预先画好的图。
 *
 * 用法：
 *   gapp --app calc|clock|files|settings|weather|... --root <盒子根>
 *        --out win.ppm [--size 972x1760] [--expr "12+8"] [--font <ttf>]
 */
#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>
#include <stdint.h>
#include <time.h>
#include <dirent.h>
#include <sys/stat.h>
#include <sys/statvfs.h>

#include "seccomp_guard.h"
#include "gfxkit.h"

#define BG_R 14
#define BG_G 22
#define BG_B 30

/* ---------------- 计算 ---------------- */

/* 只认 + - * / 和括号外的简单式子，够计算器用 */
static double eval_expr(const char *s, int *ok)
{
    double st[32];
    char op[32];
    int sp = 0, opn = 0;
    *ok = 1;
    const char *p = s;
    int expect_num = 1;
    while (*p) {
        while (*p == ' ') p++;
        if (!*p) break;
        if (expect_num) {
            char *end = NULL;
            double v = strtod(p, &end);
            if (end == p) { *ok = 0; return 0; }
            st[sp++] = v;
            p = end;
            expect_num = 0;
        } else {
            char c = *p++;
            if (c == '+' || c == '-' || c == '*' || c == '/') {
                op[opn++] = c;
                expect_num = 1;
            } else if (c == ' ') {
                continue;
            } else { *ok = 0; return 0; }
        }
    }
    if (sp == 0 || sp != opn + 1) { *ok = 0; return 0; }
    /* 先乘除 */
    for (int i = 0; i < opn; i++) {
        if (op[i] == '*' || op[i] == '/') {
            double a = st[i], b = st[i + 1];
            if (op[i] == '/' && b == 0) { *ok = 0; return 0; }
            st[i] = op[i] == '*' ? a * b : a / b;
            for (int j = i + 1; j < sp - 1; j++) st[j] = st[j + 1];
            for (int j = i; j < opn - 1; j++) op[j] = op[j + 1];
            sp--; opn--;
            i--;
        }
    }
    double acc = st[0];
    for (int i = 0; i < opn; i++) acc = op[i] == '+' ? acc + st[i + 1] : acc - st[i + 1];
    return acc;
}

static void fmt_num(char *out, size_t n, double v)
{
    if (v == (double)(long long)v && v < 1e15 && v > -1e15)
        snprintf(out, n, "%lld", (long long)v);
    else
        snprintf(out, n, "%.6g", v);
}

/* ---------------- 客机侧状态 ---------------- */

/* 应用状态就存在盒子根里，进程重启后接着用——真的落盘，不是内存里假装 */
static void state_path(char *out, size_t n, const char *root, const char *name)
{
    char d[512];
    snprintf(d, sizeof d, "%s/data/local/tmp", root);
    char tmp[600];
    snprintf(tmp, sizeof tmp, "%s", d);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') { *p = 0; mkdir(tmp, 0777); *p = '/'; }
    }
    mkdir(tmp, 0777);
    snprintf(out, n, "%s/%s", d, name);
}

static void state_get(const char *root, const char *name, const char *def, char *out, size_t n)
{
    snprintf(out, n, "%s", def);
    char p[600];
    state_path(p, sizeof p, root, name);
    FILE *f = fopen(p, "r");
    if (!f) return;
    if (fgets(out, (int)n, f)) {
        size_t l = strlen(out);
        while (l && (out[l - 1] == '\n' || out[l - 1] == '\r')) out[--l] = 0;
    }
    fclose(f);
}

static void state_set(const char *root, const char *name, const char *val)
{
    char p[600];
    state_path(p, sizeof p, root, name);
    FILE *f = fopen(p, "w");
    if (!f) return;
    fprintf(f, "%s\n", val);
    fclose(f);
}

/* ---------------- 各应用 ---------------- */

#define CALC_GAP 24

static void calc_geom(FB *fb, int *kw, int *kh, int *y0)
{
    int pad = 70;
    int w = fb->w - pad * 2;
    *kw = (w + CALC_GAP) / 4 - CALC_GAP;
    /* 键盘占满窗口下半部分：窗口多高，键就多高——之前固定 170 导致
     * 高窗口下键盘只占上半截，下面一大片空白。 */
    int top = fb->h * 26 / 100;
    int room = fb->h - top - 210;
    *kh = (room - CALC_GAP * 3) / 4;
    if (*kh < 120) *kh = 120;
    if (*kh > 300) *kh = 300;
    *y0 = top;
}

static int calc_key_at(FB *fb, int x, int y, char *out, size_t n)
{
    static const char *keys[4][4] = {
        {"7", "8", "9", "/"},
        {"4", "5", "6", "*"},
        {"1", "2", "3", "-"},
        {"0", ".", "=", "+"},
    };
    int kw, kh, y0;
    calc_geom(fb, &kw, &kh, &y0);
    for (int r = 0; r < 4; r++)
        for (int c = 0; c < 4; c++) {
            int bx = 70 + c * (kw + CALC_GAP), by = y0 + r * (kh + CALC_GAP);
            if (x >= bx && x <= bx + kw && y >= by && y <= by + kh) {
                snprintf(out, n, "%s", keys[r][c]);
                return 1;
            }
        }
    int cy = y0 + 4 * (kh + CALC_GAP);
    if (y >= cy && y <= cy + 110 && x >= 70 && x <= 70 + fb->w - 140) {
        snprintf(out, n, "C");
        return 1;
    }
    return 0;
}

static void app_calc(FB *fb, Font *f, Font *f2, const char *expr)
{
    vgrad(fb, 0, 0, fb->w, fb->h, BG_R, BG_G, BG_B, 24, 38, 48);
    int ok = 0;
    double v = eval_expr(expr, &ok);
    char res[64] = "—";
    if (ok) fmt_num(res, sizeof res, v);

    draw_text(fb, f, f2, fb->w - 60, 120, 30, 150, 170, 182, 210, 2, expr);
    draw_text(fb, f, f2, fb->w - 60, 260, 120, 255, 255, 255, 245, 2, res);
    draw_text(fb, f, f2, 60, 260, 28, 150, 170, 182, 190, 0, "=");

    static const char *keys[5][4] = {
        {"7", "8", "9", "/"},
        {"4", "5", "6", "*"},
        {"1", "2", "3", "-"},
        {"0", ".", "=", "+"},
        {"C", "括号外只算四则", "", ""},
    };
    int kw, kh, y0;
    calc_geom(fb, &kw, &kh, &y0);
    for (int r = 0; r < 4; r++) {
        for (int c = 0; c < 4; c++) {
            int x = 70 + c * (kw + CALC_GAP), y = y0 + r * (kh + CALC_GAP);
            int is_op = c == 3;
            int acc = is_op ? 30 : 255;
            round_rect(fb, x, y, kw, kh, 36,
                       is_op ? 255 : 255, is_op ? 255 : 255, is_op ? 255 : 255, acc);
            draw_text(fb, f, f2, x + kw / 2, y + kh / 2 + 26, kh > 200 ? 68 : 62,
                      18, 26, 34, 245, 1, keys[r][c]);
        }
    }
    int cyb = y0 + 4 * (kh + CALC_GAP);
    round_rect(fb, 70, cyb, fb->w - 140, 110, 34, 255, 255, 255, 26);
    draw_text(fb, f, f2, fb->w / 2, cyb + 66, 40, 236, 244, 248, 235, 1, "清空");
    draw_text(fb, f, f2, fb->w / 2, cyb + 150, 24, 150, 170, 182, 190, 1,
              "键位命中由客机进程自己判定，算式存在盒子里");
}

static void app_clock(FB *fb, Font *f, Font *f2, const char *root)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 10, 20, 28, 26, 52, 60);
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    char mode[16];
    state_get(root, "clock_mode", "24", mode, sizeof mode);
    int h12 = !strcmp(mode, "12");
    int hh = tm.tm_hour;
    if (h12) { hh = hh % 12; if (hh == 0) hh = 12; }
    char big[16], sec[8], date[80];
    snprintf(big, sizeof big, "%02d:%02d", hh, tm.tm_min);
    snprintf(sec, sizeof sec, ":%02d", tm.tm_sec);
    static const char *wd[] = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
    snprintf(date, sizeof date, "%d年%d月%d日 %s", tm.tm_year + 1900, tm.tm_mon + 1,
             tm.tm_mday, wd[tm.tm_wday % 7]);
    draw_text(fb, f, f2, fb->w / 2, fb->h / 2 - 40, 230, 255, 255, 255, 245, 1, big);
    draw_text(fb, f, f2, fb->w / 2 + 180, fb->h / 2 + 60, 60, 160, 210, 220, 220, 0, sec);
    draw_text(fb, f, f2, fb->w / 2, fb->h / 2 + 120, 40, 200, 224, 232, 215, 1, date);
    draw_text(fb, f, f2, fb->w / 2, fb->h / 2 + 200, 26, 150, 180, 190, 180, 1,
              h12 ? "12 小时制 · 点屏幕切 24 小时" : "24 小时制 · 点屏幕切 12 小时");
}

#define ROW_Y0 260
#define ROW_H 108

/* 把当前路径限制在客机根里：不允许 ".." 一路退到外面 */
static void sane_path(const char *in, char *out, size_t n)
{
    snprintf(out, n, "%s", in && in[0] ? in : "/");
    int depth = 0;
    char tmp[512];
    snprintf(tmp, sizeof tmp, "%s", out);
    char *p = tmp;
    char res[512] = "/";
    size_t rl = 1;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        char seg[128];
        size_t si = 0;
        while (*p && *p != '/' && si + 1 < sizeof seg) seg[si++] = *p++;
        seg[si] = 0;
        if (!strcmp(seg, ".")) continue;
        if (!strcmp(seg, "..")) {
            while (rl > 1 && res[rl - 1] != '/') rl--;
            if (rl > 1) rl--;
            res[rl] = 0;
            continue;
        }
        if (rl > 1) res[rl++] = '/';
        for (size_t k = 0; seg[k] && rl + 1 < sizeof res; k++) res[rl++] = seg[k];
        res[rl] = 0;
        depth++;
    }
    snprintf(out, n, "%s", res);
    (void)depth;
}

static void app_files(FB *fb, Font *f, Font *f2, const char *root, const char *dir)
{
    vgrad(fb, 0, 0, fb->w, fb->h, BG_R, BG_G, BG_B, 24, 38, 48);
    draw_text(fb, f, f2, 56, 110, 38, 255, 255, 255, 245, 0, "客机文件");
    draw_text(fb, f, f2, 56, 168, 26, 150, 180, 192, 205, 0, dir);

    char p[600];
    snprintf(p, sizeof p, "%s%s", root, dir);
    DIR *d = opendir(p);
    int n = 0;
    int at_root = !strcmp(dir, "/");
    if (!at_root) {
        round_rect(fb, 56, ROW_Y0 - 62, fb->w - 112, 96, 26, 255, 255, 255, 22);
        draw_text(fb, f, f2, 92, ROW_Y0, 32, 236, 244, 248, 235, 0, "..  上一层");
        n++;
    }
    if (d) {
        struct dirent *e;
        while ((e = readdir(d)) && n < 11) {
            if (e->d_name[0] == '.') continue;
            char full[900];
            snprintf(full, sizeof full, "%s/%s", p, e->d_name);
            struct stat st;
            int isdir = (stat(full, &st) == 0 && S_ISDIR(st.st_mode));
            int y = ROW_Y0 + n * ROW_H;
            round_rect(fb, 56, y - 62, fb->w - 112, 96, 26, 255, 255, 255, 22);
            draw_text(fb, f, f2, 92, y, 32, 236, 244, 248, 235, 0, e->d_name);
            draw_text(fb, f, f2, fb->w - 92, y, 28, 150, 176, 188, 200, 2,
                      isdir ? "目录 ›" : "文件");
            n++;
        }
        closedir(d);
    }
    if (n == 0) draw_text(fb, f, f2, fb->w / 2, 420, 32, 210, 224, 230, 210, 1,
                          "这个目录是空的");
    char cnt[300];
    snprintf(cnt, sizeof cnt, "%d 项 · 点目录继续往里", n);
    draw_text(fb, f, f2, 56, fb->h - 60, 24, 150, 176, 188, 190, 0, cnt);

    /* 客机根的可用空间：真去问一次 statvfs，不是写死的数字 */
    struct statvfs vfs;
    if (statvfs(root, &vfs) == 0) {
        unsigned long long freeb = (unsigned long long)vfs.f_bavail * vfs.f_frsize;
        unsigned long long totb = (unsigned long long)vfs.f_blocks * vfs.f_frsize;
        int cy = fb->h - 470;
        round_rect(fb, 56, cy, fb->w - 112, 250, 40, 255, 255, 255, 22);
        draw_text(fb, f, f2, 96, cy + 70, 30, 230, 242, 248, 235, 0, "客机存储");
        snprintf(cnt, sizeof cnt, "可用 %.1f GB / 共 %.1f GB",
                 freeb / 1073741824.0, totb / 1073741824.0);
        draw_text(fb, f, f2, 96, cy + 126, 28, 200, 220, 230, 210, 0, cnt);
        snprintf(cnt, sizeof cnt, "块大小 %lu · 由容器根实测", (unsigned long)vfs.f_frsize);
        draw_text(fb, f, f2, 96, cy + 174, 24, 150, 178, 190, 190, 0, cnt);
    }
}

/* 返回点中的是第几行、叫什么、是不是目录；-1 表示没点到行 */
static int files_row_at(FB *fb, const char *root, const char *dir, int x, int y,
                        char *name, size_t n, int *isdir)
{
    *isdir = 0;
    name[0] = 0;
    if (y < ROW_Y0 - 62 || x < 56 || x > fb->w - 56) return -1;
    int row = (y - (ROW_Y0 - 62)) / ROW_H;
    if (row < 0) return -1;
    int at_root = !strcmp(dir, "/");
    int idx = at_root ? row : row - 1;
    if (!at_root && row == 0) { snprintf(name, n, ".."); return 0; }
    char p[600];
    snprintf(p, sizeof p, "%s%s", root, dir);
    DIR *d = opendir(p);
    if (!d) return -1;
    struct dirent *e;
    int i = 0, hit = 0;
    while ((e = readdir(d))) {
        if (e->d_name[0] == '.') continue;
        if (i == idx) {
            snprintf(name, n, "%s", e->d_name);
            char full[900];
            snprintf(full, sizeof full, "%s/%s", p, e->d_name);
            struct stat st;
            *isdir = (stat(full, &st) == 0 && S_ISDIR(st.st_mode));
            hit = 1;
            break;
        }
        i++;
    }
    closedir(d);
    return hit ? idx : -1;
}

#define SET_TOGGLES 3

static const char *kSetToggle[SET_TOGGLES] = {"无线与网络", "蓝牙", "深色模式"};

static void app_settings(FB *fb, Font *f, Font *f2, const char *root)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 12, 20, 28, 24, 40, 50);
    draw_text(fb, f, f2, 56, 120, 40, 255, 255, 255, 245, 0, "设置");
    int n = 0;
    for (int i = 0; i < SET_TOGGLES; i++) {
        int y = ROW_Y0 + i * ROW_H;
        char key[32], v[16];
        snprintf(key, sizeof key, "set_%d", i);
        state_get(root, key, i == 0 ? "1" : "0", v, sizeof v);
        int on = atoi(v);
        round_rect(fb, 56, y - 62, fb->w - 112, 96, 26, 255, 255, 255, 24);
        draw_text(fb, f, f2, 92, y, 32, 236, 244, 248, 235, 0, kSetToggle[i]);
        int tw = 96, th = 52;
        int tx = fb->w - 92 - tw, ty = y - th / 2 - 6;
        round_rect(fb, tx, ty, tw, th, th / 2, on ? 60 : 90, on ? 190 : 110, on ? 200 : 124, 235);
        round_rect(fb, on ? tx + tw - th + 6 : tx + 6, ty + 6, th - 12, th - 12, (th - 12) / 2,
                   250, 252, 254, 250);
        n++;
    }
    static const char *items[] = {"应用与通知", "存储", "电池", "关于这台客机", NULL};
    for (int i = 0; items[i]; i++) {
        int y = ROW_Y0 + (SET_TOGGLES + i) * ROW_H;
        round_rect(fb, 56, y - 62, fb->w - 112, 96, 26, 255, 255, 255, 18);
        draw_text(fb, f, f2, 92, y, 32, 236, 244, 248, 225, 0, items[i]);
        draw_text(fb, f, f2, fb->w - 92, y, 30, 140, 168, 180, 190, 2, "›");
        n++;
    }
    draw_text(fb, f, f2, fb->w / 2, fb->h - 70, 24, 150, 176, 188, 190, 1,
              "开关状态写在客机里，关掉再开还在");
    (void)n;
}

static int settings_toggle_at(FB *fb, int x, int y)
{
    for (int i = 0; i < SET_TOGGLES; i++) {
        int ry = ROW_Y0 + i * ROW_H;
        if (y >= ry - 62 && y <= ry + 34 && x >= 56 && x <= fb->w - 56) return i;
    }
    return -1;
}

static void app_weather(FB *fb, Font *f, Font *f2)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 20, 70, 120, 40, 130, 170);
    draw_text(fb, f, f2, fb->w / 2, 300, 200, 255, 255, 255, 245, 1, "26°");
    draw_text(fb, f, f2, fb->w / 2, 400, 44, 240, 250, 255, 230, 1, "晴");
    draw_text(fb, f, f2, fb->w / 2, 500, 28, 220, 238, 245, 200, 1, "体感 27° · 湿度 48%");
    draw_text(fb, f, f2, fb->w / 2, fb->h - 90, 24, 210, 230, 240, 180, 1,
              "客机内渲染，不依赖系统 WeatherManager");
}

static void app_generic(FB *fb, Font *f, Font *f2, const char *name, const char *root)
{
    vgrad(fb, 0, 0, fb->w, fb->h, BG_R, BG_G, BG_B, 24, 38, 48);
    draw_text(fb, f, f2, fb->w / 2, 280, 64, 255, 255, 255, 245, 1, name);
    round_rect(fb, 70, 380, fb->w - 140, 260, 40, 255, 255, 255, 22);
    draw_text(fb, f, f2, 110, 460, 30, 230, 242, 248, 235, 0, "这是一个真实的客机进程");
    draw_text(fb, f, f2, 110, 520, 26, 200, 220, 230, 205, 0, "启动时读盒子根、画自己的窗口");
    draw_text(fb, f, f2, 110, 566, 26, 200, 220, 230, 205, 0, "由 mocomp 合成到桌面");
    char line[600];
    snprintf(line, sizeof line, "根目录 %s", root);
    draw_text(fb, f, f2, 110, 720, 24, 160, 185, 195, 190, 0, line);
}

/* ---------------- main ---------------- */

static const char *arg_val(int argc, char **argv, const char *k, const char *def)
{
    for (int i = 1; i + 1 < argc; i++) if (!strcmp(argv[i], k)) return argv[i + 1];
    return def;
}

int main(int argc, char **argv)
{
    seccomp_guard_install();

    const char *app = arg_val(argc, argv, "--app", "settings");
    const char *root = arg_val(argc, argv, "--root", ".");
    const char *out = arg_val(argc, argv, "--out", "win.ppm");
    const char *size = arg_val(argc, argv, "--size", "972x1760");
    const char *expr = arg_val(argc, argv, "--expr", "12+8");
    const char *fontov = arg_val(argc, argv, "--font", NULL);

    int w = 972, h = 1760;
    if (sscanf(size, "%dx%d", &w, &h) != 2 || w < 64 || h < 64) { w = 972; h = 1760; }

    FB fb;
    fb_alloc(&fb, w, h);
    if (!fb.px) { fprintf(stderr, "gapp: 内存不足\n"); return 2; }

    Font f, f2;
    memset(&f, 0, sizeof f);
    memset(&f2, 0, sizeof f2);
    char p[512];
    if (fontov && fontov[0]) font_try(&f, fontov);
    static const char *fcand[] = {
        "/system/fonts/DroidSansFallbackFull.ttf",
        "/system/fonts/NotoSansCJK-Regular.ttc",
        "/system/fonts/NotoSansSC-Regular.otf",
        "/system/fonts/LatinSans.ttf",
        "/system/fonts/Roboto-Regular.ttf", NULL
    };
    for (int i = 0; fcand[i] && !f.ok; i++) {
        snprintf(p, sizeof p, "%s%s", root, fcand[i]);
        font_try(&f, p);
    }
    /* 拉丁字体单独找：CJK 那份常常没有 ASCII 数字，键位和算式全靠它 */
    static const char *latin[] = {
        "/system/fonts/Roboto-Regular.ttf", "/system/fonts/NotoSans-Regular.ttf",
        "/system/fonts/DroidSans.ttf", "/system/fonts/LatinSans.ttf", NULL
    };
    for (int i = 0; latin[i]; i++) {
        snprintf(p, sizeof p, "%s%s", root, latin[i]);
        if (font_try(&f2, p)) break;
    }
    if (!f.ok) fprintf(stderr, "gapp: 没有可用字体\n");

    const char *tap = arg_val(argc, argv, "--tap", NULL);
    char st[256];

    if (!strcmp(app, "calc")) {
        state_get(root, "calc_expr", expr, st, sizeof st);
        if (tap) {
            int tx = 0, ty = 0;
            char k[8];
            if (sscanf(tap, "%d,%d", &tx, &ty) == 2 && calc_key_at(&fb, tx, ty, k, sizeof k)) {
                char next[256];
                if (!strcmp(k, "C")) {
                    snprintf(next, sizeof next, "0");
                } else if (!strcmp(k, "=")) {
                    int okk = 0;
                    double v = eval_expr(st, &okk);
                    if (okk) fmt_num(next, sizeof next, v);
                    else snprintf(next, sizeof next, "错误");
                } else {
                    /* 上一次是结果（纯数字）时，按运算符才接着算，按数字则重开 */
                    size_t l = strlen(st);
                    int is_num = l > 0;
                    for (size_t i = 0; i < l; i++)
                        if (!isdigit((unsigned char)st[i]) && st[i] != '.') { is_num = 0; break; }
                    char opch = k[0];
                    if (is_num && !(opch == '+' || opch == '-' || opch == '*' || opch == '/')) {
                        snprintf(next, sizeof next, "%s", k);
                    } else if (!strcmp(st, "0") && isdigit((unsigned char)opch)) {
                        snprintf(next, sizeof next, "%s", k);
                    } else if (!strcmp(st, "错误")) {
                        snprintf(next, sizeof next, "%s", k);
                    } else {
                        snprintf(next, sizeof next, "%s%s", st, k);
                    }
                }
                state_set(root, "calc_expr", next);
                snprintf(st, sizeof st, "%s", next);
                printf("gapp: 按键 %s → %s\n", k, st);
            }
        }
        app_calc(&fb, &f, &f2, st);
    }
    else if (!strcmp(app, "clock")) {
        if (tap) {
            char mode[16];
            state_get(root, "clock_mode", "24", mode, sizeof mode);
            state_set(root, "clock_mode", strcmp(mode, "24") == 0 ? "12" : "24");
        }
        app_clock(&fb, &f, &f2, root);
    }
    else if (!strcmp(app, "files")) {
        char d[512], nd[512], nm[256];
        state_get(root, "files_path", "/system", d, sizeof d);
        sane_path(d, nd, sizeof nd);
        if (tap) {
            int tx = 0, ty = 0, isdir = 0;
            if (sscanf(tap, "%d,%d", &tx, &ty) == 2 &&
                files_row_at(&fb, root, nd, tx, ty, nm, sizeof nm, &isdir) >= 0 && nm[0]) {
                char joined[512];
                if (!strcmp(nm, "..")) {
                    char *slash = strrchr(nd, '/');
                    if (slash && slash != nd) *slash = 0;
                    else snprintf(nd, sizeof nd, "/");
                    state_set(root, "files_path", nd);
                    printf("gapp: files 上一层 → %s\n", nd);
                } else if (isdir) {
                    snprintf(joined, sizeof joined, "%s/%s", !strcmp(nd, "/") ? "" : nd, nm);
                    sane_path(joined, nd, sizeof nd);
                    state_set(root, "files_path", nd);
                    printf("gapp: files 进入 %s\n", nd);
                } else {
                    state_set(root, "files_open", nm);
                    printf("gapp: files 打开文件 %s\n", nm);
                }
            }
        }
        state_get(root, "files_path", "/system", d, sizeof d);
        sane_path(d, nd, sizeof nd);
        app_files(&fb, &f, &f2, root, nd);
    }
    else if (!strcmp(app, "settings")) {
        if (tap) {
            int tx = 0, ty = 0;
            if (sscanf(tap, "%d,%d", &tx, &ty) == 2) {
                int ti = settings_toggle_at(&fb, tx, ty);
                if (ti >= 0) {
                    char key[32], v[16];
                    snprintf(key, sizeof key, "set_%d", ti);
                    state_get(root, key, ti == 0 ? "1" : "0", v, sizeof v);
                    state_set(root, key, atoi(v) ? "0" : "1");
                    printf("gapp: 设置 %s → %s\n", kSetToggle[ti], atoi(v) ? "关" : "开");
                }
            }
        }
        app_settings(&fb, &f, &f2, root);
    }
    else if (!strcmp(app, "weather")) app_weather(&fb, &f, &f2);
    else app_generic(&fb, &f, &f2, app, root);

    write_ppm(out, &fb);
    printf("gapp: app=%s %dx%d 已写 %s\n", app, w, h, out);
    free(fb.px);
    if (f.data) free(f.data);
    if (f2.data) free(f2.data);
    return 0;
}