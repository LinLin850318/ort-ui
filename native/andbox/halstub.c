/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * halstub —— 容器里的 HAL 桩。
 *
 * guest 的 SurfaceFlinger / system_server 起来后会去找一堆 HAL：
 * gralloc、composer、audio、camera、sensors、power…。真机上这些是 vendor 的 .so，
 * 普通应用的容器里一个都没有，找不到就直接 abort，表现就是"启动即退出"。
 *
 * 这里做两件事：
 *   1) prepare：把 HAL 会去读的 sysfs 节点写成普通文件（fb0 的 size/stride/名字、
 *      电池、温度、输入设备），让读这些节点的代码拿到合理值而不是 ENOENT。
 *   2) serve：连上 binder 中继，把标准 HAL 名字挨个注册成服务，任何事务都回
 *      "成功 + 空结果"。对上层来说等于"这个 HAL 存在且不报错"。
 *
 * 用法
 *   halstub prepare <盒子根>           建 sysfs/属性桩
 *   halstub serve   <盒子根> <binder socket> [--foreground]
 *   halstub list                       打印会注册的名字
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <poll.h>

#define OP_TRANSACT 0x01
#define OP_REPLY    0x02
#define OP_REGISTER 0x03
#define OP_LOOKUP   0x04
#define OP_RESULT   0x80
#define OP_INCOMING 0x81

static const char *g_names[] = {
    "android.hardware.graphics.allocator.IAllocator/default",
    "android.hardware.graphics.composer.IComposer/default",
    "android.hardware.graphics.mapper.IMapper/default",
    "android.hardware.audio.IDevicesFactory/default",
    "android.hardware.audio.effect.IFactory/default",
    "android.hardware.camera.provider.ICameraProvider/internal/0",
    "android.hardware.sensors.ISensors/default",
    "android.hardware.power.IPower/default",
    "android.hardware.lights.ILights/default",
    "android.hardware.vibrator.IVibrator/default",
    "android.hardware.wifi.IWifi/default",
    "android.hardware.bluetooth.IBluetoothHci/default",
    "android.hardware.health.IHealth/default",
    "android.hardware.thermal.IThermal/default",
    "android.hardware.memtrack.IMemtrack/default",
    "android.hardware.usb.IUsb/default",
    "android.hardware.neuralnetworks.IDevice/default",
    "android.hardware.drm.IDrmFactory/widevine",
    "android.hardware.keymaster.IKeymaster/default",
    "android.hardware.gnss.IGnss/default",
};
static const int g_nnames = (int)(sizeof g_names / sizeof *g_names);

/* ---------------- socket 基础 ---------------- */

static int read_full(int fd, void *b, size_t n)
{ size_t o = 0; while (o < n) { ssize_t r = read(fd, (char *)b + o, n - o); if (r <= 0) return -1; o += (size_t)r; } return 0; }
static int write_full(int fd, const void *b, size_t n)
{ size_t o = 0; while (o < n) { ssize_t w = write(fd, (const char *)b + o, n - o); if (w <= 0) return -1; o += (size_t)w; } return 0; }

static int send_packet(int fd, uint32_t op, const void *data, uint32_t len)
{
    uint32_t total = 4 + len;
    if (write_full(fd, &total, 4) != 0) return -1;
    if (write_full(fd, &op, 4) != 0) return -1;
    return len ? write_full(fd, data, len) : 0;
}

static int recv_packet(int fd, uint32_t *op, uint8_t *data, uint32_t cap)
{
    uint32_t len;
    if (read_full(fd, &len, 4) != 0 || len < 4 || len > cap) return -1;
    uint8_t *buf = malloc(len);
    if (!buf || read_full(fd, buf, len) != 0) { free(buf); return -1; }
    memcpy(op, buf, 4);
    memcpy(data, buf + 4, len - 4);
    free(buf);
    return (int)(len - 4);
}

static int connect_to(const char *path)
{
    int c = socket(AF_UNIX, SOCK_STREAM, 0);
    if (c < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", path);
    if (connect(c, (struct sockaddr *)&a, sizeof a) != 0) { close(c); return -1; }
    return c;
}

static int register_name(int fd, const char *name)
{
    uint32_t n = (uint32_t)strlen(name);
    uint32_t total = 4 + 4 + n;
    uint32_t op = OP_REGISTER;
    if (write_full(fd, &total, 4) || write_full(fd, &op, 4) ||
        write_full(fd, &n, 4) || write_full(fd, name, n)) return 0;
    uint32_t rop; uint8_t rd[64];
    int r = recv_packet(fd, &rop, rd, sizeof rd);
    uint32_t h = 0;
    if (r >= 4) memcpy(&h, rd, 4);
    return (int)h;
}

static int serve(const char *root, const char *sock)
{
    (void)root;
    int c = connect_to(sock);
    if (c < 0) { fprintf(stderr, "连不上 binder 中继 %s\n", sock); return 1; }
    int ok = 0;
    for (int i = 0; i < g_nnames; i++)
        if (register_name(c, g_names[i])) ok++;
    printf("HAL 桩就绪：注册 %d/%d 个接口\n", ok, g_nnames);
    fflush(stdout);

    for (;;) {
        struct pollfd p = { c, POLLIN, 0 };
        if (poll(&p, 1, 1000) < 0) { if (errno == EINTR) continue; break; }
        if (!(p.revents & (POLLIN | POLLHUP | POLLERR))) continue;
        uint32_t op; uint8_t rd[8192];
        int r = recv_packet(c, &op, rd, sizeof rd);
        if (r < 0) break;
        if (op != OP_INCOMING || r < 12) continue;
        uint32_t code, dl;
        memcpy(&code, rd + 4, 4);
        memcpy(&dl, rd + 8, 4);
        /* 一律回成功、空体：上层拿到 status=0 就会继续走它自己的流程 */
        uint32_t status = 0, out_len = 0;
        uint8_t body[8];
        memcpy(body, &status, 4);
        memcpy(body + 4, &out_len, 4);
        uint32_t total = 4 + 8;
        uint32_t rop = OP_REPLY;
        if (write_full(c, &total, 4) || write_full(c, &rop, 4) ||
            write_full(c, &code, 4) || write_full(c, &out_len, 4)) break;
    }
    close(c);
    return 0;
}

/* ---------------- sysfs / 属性桩 ---------------- */

static int write_text(const char *root, const char *path, const char *text)
{
    char full[2048];
    snprintf(full, sizeof full, "%s%s", root, path);
    char dir[2048];
    snprintf(dir, sizeof dir, "%s", full);
    for (char *p = dir + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        mkdir(dir, 0755);
        *p = '/';
    }
    FILE *f = fopen(full, "w");
    if (!f) return -1;
    fprintf(f, "%s\n", text);
    fclose(f);
    return 0;
}

static int prepare(const char *root)
{
    write_text(root, "/sys/class/graphics/fb0/name", "andbox-fb");
    write_text(root, "/sys/class/graphics/fb0/stride", "1440");
    write_text(root, "/sys/class/graphics/fb0/virtual_size", "720,2560");
    write_text(root, "/sys/class/graphics/fb0/bits_per_pixel", "16");
    write_text(root, "/sys/class/graphics/fb0/modes", "U:720x1280p-60");
    write_text(root, "/sys/class/graphics/fb0/blank", "0");
    write_text(root, "/sys/class/graphics/fb0/mode", "U:720x1280p-60");

    write_text(root, "/sys/class/power_supply/battery/capacity", "80");
    write_text(root, "/sys/class/power_supply/battery/status", "Discharging");
    write_text(root, "/sys/class/power_supply/battery/voltage_now", "4000000");
    write_text(root, "/sys/class/power_supply/battery/temp", "280");
    write_text(root, "/sys/class/power_supply/battery/present", "1");
    write_text(root, "/sys/class/thermal/thermal_zone0/temp", "35000");
    write_text(root, "/sys/class/thermal/thermal_zone0/type", "cpu");
    write_text(root, "/sys/class/leds/lcd-backlight/max_brightness", "2047");
    write_text(root, "/sys/class/leds/lcd-backlight/brightness", "1024");

    /* 输入设备：SF 的 EventHub 会扫 /dev/input，给它一个 evdev 占位名 */
    write_text(root, "/sys/class/input/event0/name", "andbox-touch");
    write_text(root, "/sys/class/input/event0/capabilities/abs", "0");

    /* vintf manifest：不写全，只声明我们有桩，避免 vintf 直接判 fatal */
    write_text(root, "/vendor/etc/vintf/manifest.xml",
               "<manifest version=\"1.0\" type=\"device\">\n"
               "  <hal format=\"aidl\"><name>android.hardware.graphics.allocator</name>"
               "<version>1</version><interface><name>IAllocator</name><instance>default</instance></interface></hal>\n"
               "  <hal format=\"aidl\"><name>android.hardware.graphics.composer</name>"
               "<version>3</version><interface><name>IComposer</name><instance>default</instance></interface></hal>\n"
               "</manifest>\n");
    write_text(root, "/dev/__properties__/andbox.hal", "stub=1");
    printf("HAL 桩节点已建：fb0 / 电池 / 温度 / 输入 / vintf\n");
    return 0;
}

int main(int argc, char **argv)
{
    if (argc >= 2 && !strcmp(argv[1], "list")) {
        for (int i = 0; i < g_nnames; i++) printf("%s\n", g_names[i]);
        return 0;
    }
    if (argc >= 3 && !strcmp(argv[1], "prepare")) return prepare(argv[2]);
    if (argc >= 4 && !strcmp(argv[1], "serve")) return serve(argv[2], argv[3]);
    fprintf(stderr, "用法: %s prepare <盒子根> | serve <盒子根> <binder socket> | list\n", argv[0]);
    return 2;
}