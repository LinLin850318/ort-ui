/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * gralloc_ortui —— 容器路线的图形缓冲区分配器（无 GPU 依赖）
 *
 * 提供标准 gralloc HAL 的 alloc/free/register/lock/unlock，
 * 缓冲区用 ashmem / memfd 表达，句柄是标准 native_handle_t（1 个 fd + 若干 int），
 * 这样 SurfaceFlinger、libgui 拿到的就是它们认识的形状。
 *
 * 用法：dlopen("gralloc.ortui.so") 或走 hw_get_module(GRALLOC_HARDWARE_MODULE_ID)。
 */
#define _GNU_SOURCE
#include "gralloc_priv.h"

#include <stdio.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>

#define PRIV_MAGIC 0x4F525447u   /* 'ORTG'：保留位，不再与 handle 字段重叠 */

/*
 * 注意：不能写成 { native_handle_t nh; int magic; ... } —— native_handle_t 的
 * data[] 是零长数组，紧随其后的字段会和 data[0] 重叠（早期这里就把 fd 覆盖成 magic，
 * lock 直接返回 -EBADF）。所以这里把 data 显式展开成定长数组，字段一个都不能重叠。
 */
#define PRIV_NUM_INTS 7   /* size,stride,height,width,format,usage,offset */

typedef struct private_handle_t {
    int version;                 /* = sizeof(native_handle_t) */
    int numFds;                  /* 1 */
    int numInts;                 /* PRIV_NUM_INTS */
    int data[1 + PRIV_NUM_INTS]; /* data[0]=fd, data[1..7]=size..offset */
} private_handle_t;

#define PH_FD(p)        ((p)->data[0])
#define PH_SIZE(p)      ((p)->data[1])
#define PH_STRIDE(p)    ((p)->data[2])
#define PH_HEIGHT(p)    ((p)->data[3])
#define PH_WIDTH(p)     ((p)->data[4])
#define PH_FORMAT(p)    ((p)->data[5])
#define PH_USAGE(p)     ((p)->data[6])
#define PH_OFFSET(p)    ((p)->data[7])

static int open_ashmem(const char *name, size_t size)
{
    int fd = -1;
#ifdef __linux__
#if defined(__aarch64__)
    fd = (int)syscall(279 /* memfd_create */, name, 0);
#else
    fd = (int)syscall(319 /* memfd_create */, name, 0);
#endif
    if (fd >= 0) {
        if (ftruncate(fd, (off_t)size) != 0) { close(fd); fd = -1; }
        return fd;
    }
#endif
    char path[256];
    snprintf(path, sizeof(path), "/dev/ashmem");
    fd = open(path, O_RDWR | O_CLOEXEC);
    if (fd >= 0) {
        /* ashmem 需要 ioctl 设名字和大小；失败也继续尝试 ftruncate */
        if (ftruncate(fd, (off_t)size) != 0) { close(fd); return -1; }
        return fd;
    }
    snprintf(path, sizeof(path), "/tmp/ortui-gralloc-%d.buf", (int)getpid());
    fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd >= 0) {
        unlink(path);
        if (ftruncate(fd, (off_t)size) != 0) { close(fd); return -1; }
    }
    return fd;
}

static int gr_alloc(alloc_device_t *dev, int w, int h, int format, int usage,
                    buffer_handle_t *handle, int *stride)
{
    (void)dev;
    if (!handle || w <= 0 || h <= 0) return -EINVAL;
    if (format != 1 /* HAL_PIXEL_FORMAT_RGBA_8888 */ && format != 5 /* BGRA_8888 */) {
        /* 其余格式先按 4 字节/像素处理，至少尺寸算对 */
    }
    int bpp = 4;
    int st = (w + 15) & ~15;                  /* 16 像素对齐，等同多数实现的 stride */
    size_t bytes = (size_t)st * (size_t)h * (size_t)bpp;

    int fd = open_ashmem("ortui-gralloc", bytes);
    if (getenv("GRALLOC_DEBUG")) fprintf(stderr, "[gr] alloc %dx%d bytes=%zu fd=%d\n", w, h, bytes, fd);
    if (fd < 0) return -errno;

    private_handle_t *ph = (private_handle_t *)calloc(1, sizeof(private_handle_t));
    if (!ph) { close(fd); return -ENOMEM; }
    ph->version = (int)sizeof(native_handle_t);
    ph->numFds = 1;
    ph->numInts = PRIV_NUM_INTS;
    PH_FD(ph) = fd;
    PH_SIZE(ph) = (int)bytes;
    PH_STRIDE(ph) = st;
    PH_HEIGHT(ph) = h;
    PH_WIDTH(ph) = w;
    PH_FORMAT(ph) = format;
    PH_USAGE(ph) = usage;
    PH_OFFSET(ph) = 0;

    if (stride) *stride = st;
    *handle = (buffer_handle_t)ph;
    if (getenv("GRALLOC_DEBUG")) fprintf(stderr, "[gr] handle=%p stride=%d fd=%d\n", (void*)ph, st, PH_FD(ph));
    return 0;
}

static int gr_free(alloc_device_t *dev, buffer_handle_t handle)
{
    (void)dev;
    if (!handle) return -EINVAL;
    private_handle_t *ph = (private_handle_t *)handle;
    int fd = ph->numFds > 0 ? PH_FD(ph) : -1;
    if (fd >= 0) close(fd);
    free(ph);
    return 0;
}

static int gr_register(gralloc_module_t const *m, buffer_handle_t h) { (void)m; (void)h; return 0; }
static int gr_unregister(gralloc_module_t const *m, buffer_handle_t h) { (void)m; (void)h; return 0; }

/* handle -> 已映射基址，避免重复 mmap 泄漏 */
#define LOCK_SLOTS 16
static struct { buffer_handle_t h; void *base; size_t len; } g_maps[LOCK_SLOTS];

static void *map_lookup(buffer_handle_t h, size_t *len)
{
    for (int i = 0; i < LOCK_SLOTS; i++)
        if (g_maps[i].h == h) { if (len) *len = g_maps[i].len; return g_maps[i].base; }
    return NULL;
}

static void map_store(buffer_handle_t h, void *base, size_t len)
{
    for (int i = 0; i < LOCK_SLOTS; i++) {
        if (!g_maps[i].h) { g_maps[i].h = h; g_maps[i].base = base; g_maps[i].len = len; return; }
    }
}

static void map_remove(buffer_handle_t h, void **base, size_t *len)
{
    for (int i = 0; i < LOCK_SLOTS; i++) {
        if (g_maps[i].h == h) {
            if (base) *base = g_maps[i].base;
            if (len) *len = g_maps[i].len;
            g_maps[i].h = NULL; g_maps[i].base = NULL; g_maps[i].len = 0;
            return;
        }
    }
}

static int gr_lock(gralloc_module_t const *m, buffer_handle_t handle, int usage,
                   int l, int t, int w, int h, void **vaddr)
{
    (void)m;
    if (!handle || !vaddr) return -EINVAL;
    private_handle_t *ph = (private_handle_t *)handle;
    int fd = PH_FD(ph);
    if (fd < 0) return -EBADF;

    /* 统一按整块映射（同一 handle 只映射一次），l/t/w/h 只用于返回偏移后的地址 */
    size_t mlen = 0;
    void *base = map_lookup(handle, &mlen);
    if (!base) {
        base = mmap(NULL, (size_t)PH_SIZE(ph), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (base == MAP_FAILED) return -errno;
        map_store(handle, base, (size_t)PH_SIZE(ph));
    }
    int stride_bytes = PH_STRIDE(ph) * 4;
    *vaddr = (uint8_t *)base + (size_t)PH_OFFSET(ph) + (size_t)t * (size_t)stride_bytes + (size_t)l * 4;
    (void)usage; (void)w; (void)h;
    return 0;
}

static int gr_unlock(gralloc_module_t const *m, buffer_handle_t handle)
{
    (void)m;
    if (!handle) return -EINVAL;
    void *base = NULL;
    size_t len = 0;
    map_remove(handle, &base, &len);
    if (base && len) return munmap(base, len) == 0 ? 0 : -errno;
    return 0;
}

static int gr_perform(gralloc_module_t const *m, int op, ...)
{
    (void)m;
    va_list ap;
    va_start(ap, op);
    int rc = -EINVAL;
    if (op == GRALLOC_MODULE_PERFORM_GET_WIDTH) {
        buffer_handle_t h = va_arg(ap, buffer_handle_t);
        int *out = va_arg(ap, int *);
        if (h && out) { *out = PH_WIDTH((private_handle_t *)h); rc = 0; }
    } else if (op == GRALLOC_MODULE_PERFORM_GET_HEIGHT) {
        buffer_handle_t h = va_arg(ap, buffer_handle_t);
        int *out = va_arg(ap, int *);
        if (h && out) { *out = PH_HEIGHT((private_handle_t *)h); rc = 0; }
    } else if (op == GRALLOC_MODULE_PERFORM_GET_STRIDE) {
        buffer_handle_t h = va_arg(ap, buffer_handle_t);
        int *out = va_arg(ap, int *);
        if (h && out) { *out = PH_STRIDE((private_handle_t *)h); rc = 0; }
    }
    va_end(ap);
    return rc;
}

static int gr_close(hw_device_t *dev)
{
    free(dev);
    return 0;
}

static int gr_open(const hw_module_t *module, const char *id, hw_device_t **device)
{
    (void)id;
    alloc_device_t *dev = (alloc_device_t *)calloc(1, sizeof(alloc_device_t));
    if (!dev) return -ENOMEM;
    dev->common.tag = HARDWARE_DEVICE_TAG;
    dev->common.version = 0;
    dev->common.module = (hw_module_t *)module;
    dev->common.close = gr_close;
    dev->alloc = gr_alloc;
    dev->free = gr_free;
    *device = &dev->common;
    return 0;
}

static hw_module_methods_t g_methods = { .open = gr_open };

__attribute__((visibility("default")))
gralloc_module_t HAL_MODULE_INFO_SYM = {
    .common = {
        HARDWARE_MODULE_TAG, 0, 0,
        GRALLOC_HARDWARE_MODULE_ID,
        "ORT-UI software gralloc",
        "ORT-UI",
        &g_methods,
        NULL,
        {0}
    },
    .registerBuffer = gr_register,
    .unregisterBuffer = gr_unregister,
    .lock = gr_lock,
    .unlock = gr_unlock,
    .perform = gr_perform,
    .lock_ycbcr = NULL,
    .lockAsync = NULL,
    .unlockAsync = NULL,
    .lockAsync_ycbcr = NULL,
    .reserved_proc = {0},
};

__attribute__((visibility("default")))
gralloc_module_t *ortui_gralloc_module(void) { return &HAL_MODULE_INFO_SYM; }

/*
 * 给合成器（HWC）/ 截图用的扁平接口：不经过 gralloc_module_t 的函数指针表，
 * 直接拿 map/unmap，省掉调用方去猜结构体偏移。
 */
__attribute__((visibility("default")))
void *ortui_gralloc_map(const native_handle_t *h, int *stride, int *w, int *ht)
{
    if (!h || h->numInts < PRIV_NUM_INTS) return NULL;
    const private_handle_t *ph = (const private_handle_t *)h;
    int fd = PH_FD(ph);
    if (fd < 0) return NULL;
    void *base = map_lookup((buffer_handle_t)h, NULL);
    if (!base) {
        base = mmap(NULL, (size_t)PH_SIZE(ph), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (base == MAP_FAILED) return NULL;
        map_store((buffer_handle_t)h, base, (size_t)PH_SIZE(ph));
    }
    if (stride) *stride = PH_STRIDE(ph);
    if (w) *w = PH_WIDTH(ph);
    if (ht) *ht = PH_HEIGHT(ph);
    return base;
}

__attribute__((visibility("default")))
void ortui_gralloc_unmap(const native_handle_t *h)
{
    if (!h) return;
    void *base = NULL; size_t len = 0;
    map_remove((buffer_handle_t)h, &base, &len);
    if (base && len) munmap(base, len);
}