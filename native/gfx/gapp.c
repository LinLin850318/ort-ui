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
#include <stdint.h>
#include <time.h>
#include <dirent.h>
#include <sys/stat.h>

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

/* ---------------- 各应用 ---------------- */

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
    int kw = (fb->w - 140) / 4, kh = 170, y0 = 400;
    for (int r = 0; r < 4; r++) {
        for (int c = 0; c < 4; c++) {
            int x = 70 + c * kw, y = y0 + r * (kh + 24);
            int is_op = c == 3;
            int acc = is_op ? 30 : 255;
            round_rect(fb, x, y, kw - 20, kh, 36,
                       is_op ? 255 : 255, is_op ? 255 : 255, is_op ? 255 : 255, acc);
            draw_text(fb, f, f2, x + (kw - 20) / 2, y + kh / 2 + 26, 62,
                      18, 26, 34, 245, 1, keys[r][c]);
        }
    }
    draw_text(fb, f, f2, 70, y0 + 4 * (kh + 24) + 40, 26, 150, 170, 182, 200, 0,
              "算式由客机进程自己算，结果直接画在窗口里");
}

static void app_clock(FB *fb, Font *f, Font *f2)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 10, 20, 28, 26, 52, 60);
    time_t now = time(NULL);
    struct tm tm;
    localtime_r(&now, &tm);
    char big[16], sec[8], date[80];
    snprintf(big, sizeof big, "%02d:%02d", tm.tm_hour, tm.tm_min);
    snprintf(sec, sizeof sec, ":%02d", tm.tm_sec);
    static const char *wd[] = {"周日", "周一", "周二", "周三", "周四", "周五", "周六"};
    snprintf(date, sizeof date, "%d年%d月%d日 %s", tm.tm_year + 1900, tm.tm_mon + 1,
             tm.tm_mday, wd[tm.tm_wday % 7]);
    draw_text(fb, f, f2, fb->w / 2, fb->h / 2 - 40, 230, 255, 255, 255, 245, 1, big);
    draw_text(fb, f, f2, fb->w / 2 + 180, fb->h / 2 + 60, 60, 160, 210, 220, 220, 0, sec);
    draw_text(fb, f, f2, fb->w / 2, fb->h / 2 + 120, 40, 200, 224, 232, 215, 1, date);
    draw_text(fb, f, f2, fb->w / 2, fb->h / 2 + 200, 26, 150, 180, 190, 180, 1,
              "时间取自客机进程的 localtime");
}

static void app_files(FB *fb, Font *f, Font *f2, const char *root)
{
    vgrad(fb, 0, 0, fb->w, fb->h, BG_R, BG_G, BG_B, 24, 38, 48);
    draw_text(fb, f, f2, 60, 120, 40, 255, 255, 255, 245, 0, "客机文件");
    char p[512];
    snprintf(p, sizeof p, "%s/system", root);
    DIR *d = opendir(p);
    int n = 0;
    if (d) {
        struct dirent *e;
        while ((e = readdir(d)) && n < 12) {
            if (e->d_name[0] == '.') continue;
            char full[900];
            snprintf(full, sizeof full, "%s/%s", p, e->d_name);
            struct stat st;
            int isdir = (stat(full, &st) == 0 && S_ISDIR(st.st_mode));
            int y = 220 + n * 108;
            round_rect(fb, 60, y - 62, fb->w - 120, 96, 26, 255, 255, 255, 22);
            draw_text(fb, f, f2, 96, y, 32, 236, 244, 248, 235, 0, e->d_name);
            draw_text(fb, f, f2, fb->w - 96, y, 28, 150, 176, 188, 200, 2,
                      isdir ? "目录" : "文件");
            n++;
        }
        closedir(d);
    }
    if (n == 0) draw_text(fb, f, f2, fb->w / 2, 400, 34, 210, 224, 230, 210, 1,
                          "这个客机根里没有 system 目录");
    char cnt[64];
    snprintf(cnt, sizeof cnt, "读到 %d 项 · 来自 %s/system", n, root);
    draw_text(fb, f, f2, 60, fb->h - 60, 24, 150, 176, 188, 190, 0, cnt);
}

static void app_settings(FB *fb, Font *f, Font *f2, const char *root)
{
    vgrad(fb, 0, 0, fb->w, fb->h, 12, 20, 28, 24, 40, 50);
    draw_text(fb, f, f2, 60, 120, 40, 255, 255, 255, 245, 0, "设置");
    static const char *items[] = {"无线与网络", "显示与亮度", "应用与通知", "存储",
                                  "电池", "关于这台客机", NULL};
    for (int i = 0; items[i]; i++) {
        int y = 220 + i * 108;
        round_rect(fb, 50, y - 62, fb->w - 100, 96, 26, 255, 255, 255, 24);
        draw_text(fb, f, f2, 92, y, 32, 236, 244, 248, 235, 0, items[i]);
        draw_text(fb, f, f2, fb->w - 92, y, 30, 140, 168, 180, 190, 2, "›");
    }
    draw_text(fb, f, f2, 60, fb->h - 60, 24, 150, 176, 188, 190, 0, root);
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

    if (!strcmp(app, "calc")) app_calc(&fb, &f, &f2, expr);
    else if (!strcmp(app, "clock")) app_clock(&fb, &f, &f2);
    else if (!strcmp(app, "files")) app_files(&fb, &f, &f2, root);
    else if (!strcmp(app, "settings")) app_settings(&fb, &f, &f2, root);
    else if (!strcmp(app, "weather")) app_weather(&fb, &f, &f2);
    else app_generic(&fb, &f, &f2, app, root);

    write_ppm(out, &fb);
    printf("gapp: app=%s %dx%d 已写 %s\n", app, w, h, out);
    free(fb.px);
    if (f.data) free(f.data);
    if (f2.data) free(f2.data);
    return 0;
}