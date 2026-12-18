/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 宿主自检：按 AOSP 的字节偏移直接取函数指针，避免结构体声明猜错 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <dlfcn.h>

typedef const void *bh;
static void *at(void *p, size_t off) { void *v; memcpy(&v, (char*)p + off, sizeof v); return v; }
static int iat(void *p, size_t off) { int v; memcpy(&v, (char*)p + off, sizeof v); return v; }

int main(int argc, char **argv)
{
    /* 宿主上给绝对路径，Android 上就在当前目录旁 */
    const char *so = argc > 1 ? argv[1] : "gralloc.ortui.so";
    void *h = dlopen(so, RTLD_NOW);
    if (!h) { printf("dlopen: %s\n", dlerror()); return 1; }
    void *(*getmod)(void) = dlsym(h, "ortui_gralloc_module");
    if (!getmod) { printf("no ortui_gralloc_module\n"); return 1; }
    char *mod = getmod();
    printf("module=%p methods=%p\n", mod, at(mod, 32));

    /* hw_module_methods_t 只有 open 一个指针；hw_module_t 里 methods 在偏移 32 */
    int (*open_)(void*, const char*, void**) = at(at(mod, 32), 0);
    void *dev = NULL;
    int rc = open_(mod, "gpu0", &dev);
    printf("open rc=%d dev=%p\n", rc, dev);
    if (rc) return 1;

    /* alloc_device_t: hw_device_t 72 字节，alloc 在 72，free 在 80 */
    int (*alloc_)(void*, int,int,int,int, bh*, int*) = at(dev, 72);
    int (*free_)(void*, bh) = at(dev, 80);

    bh handle = NULL; int stride = 0;
    rc = alloc_(dev, 64, 48, 1, 0x40, &handle, &stride);
    printf("alloc rc=%d stride=%d handle=%p\n", rc, stride, handle);
    if (rc) return 1;

    /* gralloc_module_t 里 lock 在 152+16，unlock 在 152+24 */
    int (*lock_)(void*, bh, int,int,int,int,int, void**) = at(mod, 152+16);
    int (*unlock_)(void*, bh) = at(mod, 152+24);

    void *base = NULL;
    rc = lock_(mod, handle, 0x40, 0, 0, 64, 48, &base);
    printf("lock rc=%d base=%p\n", rc, base);
    if (rc) return 1;

    unsigned char *p = base;
    for (int y = 0; y < 48; y++)
        for (int x = 0; x < 64; x++) {
            unsigned char *q = p + (size_t)y * stride * 4 + x * 4;
            q[0] = (unsigned char)(x * 4); q[1] = (unsigned char)(y * 5);
            q[2] = 200; q[3] = 255;
        }
    unlock_(mod, handle);

    void *b2 = NULL;
    lock_(mod, handle, 0x40, 0, 0, 64, 48, &b2);
    unsigned char *q2 = b2;
    printf("readback (10,10)=%d,%d,%d,%d  (63,47)=%d,%d,%d,%d\n",
        q2[(10*stride+10)*4], q2[(10*stride+10)*4+1], q2[(10*stride+10)*4+2], q2[(10*stride+10)*4+3],
        q2[(47*stride+63)*4], q2[(47*stride+63)*4+1], q2[(47*stride+63)*4+2], q2[(47*stride+63)*4+3]);

    /* 导 PPM 便于肉眼看 */
    const char *outp = argc > 2 ? argv[2] : "gralloc_out.ppm";
    FILE *f = fopen(outp, "wb");
    fprintf(f, "P6\n64 48\n255\n");
    for (int y = 0; y < 48; y++)
        for (int x = 0; x < 64; x++) {
            unsigned char *q = q2 + (size_t)y * stride * 4 + x * 4;
            fwrite(q, 1, 3, f);
        }
    fclose(f);
    unlock_(mod, handle);
    free_(dev, handle);
    printf("freed, %s written\n", outp);
    return 0;
}
