/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * hwl —— libhardware 的替身。
 *
 * guest 里调 hw_get_module("gralloc") 的地方（SurfaceFlinger 老路径、camera、
 * audio 的 legacy HAL）如果拿不到模块就直接退出。这里返回一个"空但合法"的模块：
 *   - 结构体字段齐全，tag/api 版本对得上，id/name 是真的
 *   - methods->open 总成功，给一个 tag=0 的 device，close 是空操作
 *
 * 不实现任何真实能力，目的只是让上层的判断从"没有这个 HAL"变成"有，能用"，
 * 后面真有 vendor 库时把它放前面即可覆盖。
 *
 * 编译成 .so，放进盒子 system/lib64，由 init 写进 LD_PRELOAD。
 */
#define _GNU_SOURCE
#include <stdint.h>
#include <string.h>
#include <stdlib.h>

typedef struct hw_module_t hw_module_t;
typedef struct hw_device_t hw_device_t;

struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    hw_module_t *module;
    uint32_t reserved[12];
    int (*close)(hw_device_t *device);
};

struct hw_module_methods_t {
    int (*open)(const hw_module_t *module, const char *id, hw_device_t **device);
};

struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char *id;
    const char *name;
    const char *author;
    struct hw_module_methods_t *methods;
    void *dso;
    uint32_t reserved[32 - 7];
};

#define HARDWARE_MODULE_TAG 0x00100000u
#define HARDWARE_DEVICE_TAG 0x00000001u
#define HARDWARE_MAKE_API_VERSION(maj, min) ((((maj) & 0xff) << 8) | ((min) & 0xff))

static int stub_close(hw_device_t *dev) { (void)dev; return 0; }

static int stub_open(const hw_module_t *module, const char *id, hw_device_t **device)
{
    (void)id;
    if (!device) return -1;
    hw_device_t *d = calloc(1, sizeof *d);
    if (!d) return -1;
    d->tag = HARDWARE_DEVICE_TAG;
    d->version = 0;
    d->module = (hw_module_t *)module;
    d->close = stub_close;
    *device = d;
    return 0;
}

static struct hw_module_methods_t g_methods = { stub_open };

/* 一次只为最近请求的 id 生成模块，够用且省内存 */
static hw_module_t g_mod;
static char g_id[128], g_name[160];

int hw_get_module(const char *id, const hw_module_t **module)
{
    if (!module) return -1;
    if (!id) id = "stub";
    memset(&g_mod, 0, sizeof g_mod);
    snprintf(g_id, sizeof g_id, "%s", id);
    snprintf(g_name, sizeof g_name, "andbox stub %s", id);
    g_mod.tag = HARDWARE_MODULE_TAG | (0 << 8) | 0;
    g_mod.module_api_version = HARDWARE_MAKE_API_VERSION(1, 0);
    g_mod.hal_api_version = HARDWARE_MAKE_API_VERSION(1, 0);
    g_mod.id = g_id;
    g_mod.name = g_name;
    g_mod.author = "andbox";
    g_mod.methods = &g_methods;
    g_mod.dso = NULL;
    *module = &g_mod;
    return 0;
}

int hw_get_module_by_class(const char *class_id, const char *inst, const hw_module_t **module)
{
    if (inst && *inst) {
        char buf[160];
        snprintf(buf, sizeof buf, "%s.%s", class_id, inst);
        return hw_get_module(buf, module);
    }
    return hw_get_module(class_id, module);
}

/* 老代码会直接拿这个符号判断是否支持 64 位 HAL */
int hw_get_module_supported(const char *id) { (void)id; return 1; }