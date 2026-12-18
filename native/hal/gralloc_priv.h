/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * gralloc_priv.h —— 与 AOSP hardware/gralloc.h 对齐的最小结构布局
 *
 * 只保留容器路线必须用到的字段，顺序、尺寸、对齐都必须和 AOSP 一致，
 * 否则 SurfaceFlinger 那边把指针一强转就会读出垃圾。
 */
#ifndef ORTUI_GRALLOC_PRIV_H
#define ORTUI_GRALLOC_PRIV_H

#include <stdint.h>
#include <stddef.h>
#include <sys/types.h>
#include <unistd.h>

/* ---- hardware/libhardware/include/hardware/hardware.h ---- */
#define MAKE_TAG_CONSTANT(a, b, c, d) (((a) << 24) | ((b) << 16) | ((c) << 8) | (d))
#define HARDWARE_MODULE_TAG MAKE_TAG_CONSTANT('H', 'W', 'M', 'T')
#define HARDWARE_DEVICE_TAG MAKE_TAG_CONSTANT('H', 'W', 'D', 'T')
#define GRALLOC_HARDWARE_MODULE_ID "gralloc"
#define GRALLOC_HARDWARE_GPU0 "gpu0"

struct hw_device_t;
typedef struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char *id;
    const char *name;
    const char *author;
    struct hw_module_methods_t *methods;
    void *dso;
    uint32_t reserved[32 - 7];
} hw_module_t;

typedef struct hw_module_methods_t {
    int (*open)(const struct hw_module_t *module, const char *id, struct hw_device_t **device);
} hw_module_methods_t;

typedef struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    struct hw_module_t *module;
    uint32_t reserved[12];
    int (*close)(struct hw_device_t *device);
} hw_device_t;

/* ---- native_handle ---- */
typedef struct native_handle {
    int version;
    int numFds;
    int numInts;
    int data[0];
} native_handle_t;

#define NATIVE_HANDLE_SIZE(numFds, numInts) \
    (sizeof(native_handle_t) + sizeof(int) * ((numFds) + (numInts)))

/* ---- gralloc.h ---- */
typedef const native_handle_t *buffer_handle_t;
enum {
    GRALLOC_USAGE_SW_READ_NEVER = 0x00000000,
    GRALLOC_USAGE_SW_READ_RARELY = 0x00000002,
    GRALLOC_USAGE_SW_READ_OFTEN = 0x00000004,
    GRALLOC_USAGE_SW_WRITE_NEVER = 0x00000000,
    GRALLOC_USAGE_SW_WRITE_RARELY = 0x00000020,
    GRALLOC_USAGE_SW_WRITE_OFTEN = 0x00000040,
    GRALLOC_USAGE_HW_TEXTURE = 0x00000100,
    GRALLOC_USAGE_HW_RENDER = 0x00000200,
    GRALLOC_USAGE_HW_FB = 0x00001000,
};

enum {
    GRALLOC_MODULE_PERFORM_CREATE_HANDLE_FROM_BUFFER = 0x08000000 + 1,
    GRALLOC_MODULE_PERFORM_GET_STRIDE = 0x08000000 + 3,
    GRALLOC_MODULE_PERFORM_GET_WIDTH = 0x08000000 + 4,
    GRALLOC_MODULE_PERFORM_GET_HEIGHT = 0x08000000 + 5,
};

typedef struct gralloc_module_t {
    hw_module_t common;
    int (*registerBuffer)(struct gralloc_module_t const *module, buffer_handle_t handle);
    int (*unregisterBuffer)(struct gralloc_module_t const *module, buffer_handle_t handle);
    int (*lock)(struct gralloc_module_t const *module, buffer_handle_t handle, int usage,
                int l, int t, int w, int h, void **vaddr);
    int (*unlock)(struct gralloc_module_t const *module, buffer_handle_t handle);
    int (*perform)(struct gralloc_module_t const *module, int op, ...);
    int (*lock_ycbcr)(struct gralloc_module_t const *module, buffer_handle_t handle, int usage,
                      int l, int t, int w, int h, void *ycbcr);
    int (*lockAsync)(struct gralloc_module_t const *module, buffer_handle_t handle, int usage,
                     int l, int t, int w, int h, void **vaddr, int fenceFd);
    int (*unlockAsync)(struct gralloc_module_t const *module, buffer_handle_t handle, int *fenceFd);
    int (*lockAsync_ycbcr)(struct gralloc_module_t const *module, buffer_handle_t handle, int usage,
                           int l, int t, int w, int h, void *ycbcr, int fenceFd);
    void *reserved_proc[4];
} gralloc_module_t;

typedef buffer_handle_t gralloc_handle_t;

typedef struct alloc_device_t {
    hw_device_t common;
    int (*alloc)(struct alloc_device_t *dev, int w, int h, int format, int usage,
                 buffer_handle_t *handle, int *stride);
    int (*free)(struct alloc_device_t *dev, buffer_handle_t handle);
    void *reserved_proc[4];
} alloc_device_t;

#endif