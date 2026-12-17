// SPDX-License-Identifier: GPL-3.0-or-later
/* ANGLE 原生链路自检：dlopen libEGL_angle.so/libGLESv2_angle.so，解析 EGL/GLES 核心符号，
 * 尝试 eglGetDisplay + eglInitialize（无 Vulkan 驱动时 eglInitialize 返回失败是预期，如实打印）。 */
#include <stdio.h>
#include <dlfcn.h>
#include <string.h>
#include <stdint.h>
typedef void *(*getdisp_t)(void *);
typedef unsigned int (*init_t)(void *, int *, int *);
typedef void *(*getsym_t)(const char *);
int main(void) {
    void *egl = dlopen("libEGL_angle.so", RTLD_NOW | RTLD_GLOBAL);
    if (!egl) { printf("FAIL dlopen libEGL_angle.so: %s\n", dlerror()); return 1; }
    void *gl = dlopen("libGLESv2_angle.so", RTLD_NOW | RTLD_GLOBAL);
    if (!gl) { printf("FAIL dlopen libGLESv2_angle.so: %s\n", dlerror()); return 2; }
    getdisp_t gd = (getdisp_t)dlsym(egl, "eglGetDisplay");
    init_t init = (init_t)dlsym(egl, "eglInitialize");
    getsym_t gp = (getsym_t)dlsym(egl, "eglGetProcAddress");
    void *glGetString = dlsym(gl, "glGetString");
    if (!gd || !init || !gp || !glGetString) { printf("FAIL symbols missing\n"); return 3; }
    void *dpy = gd((void *)0);
    printf("dlopen ok dpy=%p\n", dpy);
    if (!dpy) { printf("ANGLE selftest: libs+symbols ok, eglGetDisplay=NULL\n"); return 0; }
    int maj = 0, min = 0;
    unsigned int ok = init(dpy, &maj, &min);
    printf("ANGLE selftest: libs+symbols ok, eglInitialize=%u (%d.%d)%s\n", ok, maj, min, ok ? " ACTIVE" : " (no Vulkan/GLES driver)");
    return 0;
}
