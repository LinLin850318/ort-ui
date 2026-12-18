/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * fbtool —— 容器的显示通路。
 *
 * 宿主没有可用的 /dev/fb0（也没权限），于是盒子内提供 <root>/dev/graphics/fb0：
 * guest 按 RGB565 往里写，fbtool 把它落成 PPM。这样 guest 的绘制结果
 * 能被宿主看到、能截图、能进相册，不需要 SurfaceFlinger 也不需要 gfxstream。
 *
 * 用法:
 *   fbtool init <盒子根> [宽] [高]      建一块 640x480 的 fb0
 *   fbtool dump <盒子根> <输出.ppm>     把当前帧转成 PPM
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <sys/stat.h>
#include <unistd.h>
#include <errno.h>

#define FB_MAGIC "ANDFB01\n"
#define DEFAULT_W 640
#define DEFAULT_H 480

struct fb_header {
    char magic[8];
    uint32_t width;
    uint32_t height;
    uint32_t bpp;
    uint32_t stride;
};

static int fb_path(char *out, size_t cap, const char *root)
{
    return snprintf(out, cap, "%s/dev/graphics/fb0", root) < (int)cap;
}

static int do_init(const char *root, int w, int h)
{
    char dev[4096], dir[4096], path[4352];
    snprintf(dev, sizeof dev, "%s/dev", root);
    if (mkdir(dev, 0755) != 0 && errno != EEXIST) { perror("mkdir dev"); return 1; }
    snprintf(dir, sizeof dir, "%s/dev/graphics", root);
    if (mkdir(dir, 0755) != 0 && errno != EEXIST) { perror("mkdir graphics"); return 1; }
    if (!fb_path(path, sizeof path, root)) return 1;

    struct fb_header hd;
    memcpy(hd.magic, FB_MAGIC, 8);
    hd.width = (uint32_t)w;
    hd.height = (uint32_t)h;
    hd.bpp = 16;
    hd.stride = (uint32_t)w * 2;

    FILE *f = fopen(path, "wb");
    if (!f) { perror("fb0"); return 1; }
    fwrite(&hd, sizeof hd, 1, f);
    /* 底色：深灰，避免全黑看不出有没有内容。 */
    uint16_t *line = malloc((size_t)hd.stride);
    for (int x = 0; x < w; x++) line[x] = 0x2104;
    for (int y = 0; y < h; y++) fwrite(line, 1, hd.stride, f);
    free(line);
    fclose(f);
    printf("fb0 已建：%dx%d RGB565 @ %s\n", w, h, path);
    return 0;
}

static int do_dump(const char *root, const char *out)
{
    char path[4352];
    if (!fb_path(path, sizeof path, root)) return 1;
    FILE *f = fopen(path, "rb");
    if (!f) { perror("open fb0"); return 1; }
    struct fb_header hd;
    if (fread(&hd, sizeof hd, 1, f) != 1 || memcmp(hd.magic, FB_MAGIC, 8) != 0) {
        fprintf(stderr, "不是 fbtool 生成的 fb0\n");
        fclose(f);
        return 1;
    }
    FILE *o = fopen(out, "wb");
    if (!o) { perror("open out"); fclose(f); return 1; }
    fprintf(o, "P6\n%u %u\n255\n", hd.width, hd.height);
    uint8_t *line = malloc(hd.stride);
    for (uint32_t y = 0; y < hd.height; y++) {
        if (fread(line, 1, hd.stride, f) != hd.stride) break;
        for (uint32_t x = 0; x < hd.width; x++) {
            uint16_t v = (uint16_t)(line[x * 2] | (line[x * 2 + 1] << 8));
            uint8_t rgb[3] = {
                (uint8_t)(((v >> 11) & 0x1f) * 255 / 31),
                (uint8_t)(((v >> 5) & 0x3f) * 255 / 63),
                (uint8_t)((v & 0x1f) * 255 / 31)
            };
            fwrite(rgb, 1, 3, o);
        }
    }
    free(line);
    fclose(o);
    fclose(f);
    printf("已导出 %s（%ux%u）\n", out, hd.width, hd.height);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc >= 3 && strcmp(argv[1], "init") == 0) {
        int w = argc > 3 ? atoi(argv[3]) : DEFAULT_W;
        int h = argc > 4 ? atoi(argv[4]) : DEFAULT_H;
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) { fprintf(stderr, "尺寸不合法\n"); return 2; }
        return do_init(argv[2], w, h);
    }
    if (argc >= 4 && strcmp(argv[1], "dump") == 0) return do_dump(argv[2], argv[3]);
    fprintf(stderr, "用法: %s init <根> [宽] [高] | %s dump <根> <out.ppm>\n", argv[0], argv[0]);
    return 2;
}