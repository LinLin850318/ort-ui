/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * gfxenc —— 客机侧 EGL / GLES2 录制壳（对标 AndVM 的 guest_egl / gles2_enc）。
 *
 * 客机进程里链接 libgfxenc.so 后调用标准 EGL/GLES2 符号：本库不直接光栅化，
 * 而是把调用录成 ASG 命令流（见 gfxstream_proto.h），在 eglSwapBuffers 时
 * 通过 Unix 域套接字发给宿主 gfxstreamd 重放；未设 GFXSTREAM_SOCK 时把流
 * 导出到 GFXSTREAM_DUMP 指定的文件（或丢弃）。
 *
 * 支持范围（够一帧典型 app 渲染）：
 *   EGL: eglGetDisplay / eglInitialize / eglChooseConfig / eglGetConfigAttrib /
 *        eglCreateWindowSurface / eglCreateContext / eglMakeCurrent /
 *        eglSwapBuffers / eglDestroy* / eglBindAPI / eglGetError / eglTerminate
 *   GLES2: glCreateShader / glShaderSource / glCompileShader / glCreateProgram /
 *          glAttachShader / glLinkProgram / glUseProgram / glGenTextures /
 *          glBindTexture / glTexImage2D / glClearColor / glClear / glColor4f /
 *          glViewport / glDrawArrays / glFinish / glGetError
 *
 * 原生窗口约定：EGLNativeWindowType 指向 struct gfe_window { int width, height; }。
 */
#ifndef ORTUI_GFXENC_H
#define ORTUI_GFXENC_H
#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef int EGLint;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;
typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLSurface;
typedef void *EGLContext;
typedef void *EGLNativeWindowType;
typedef unsigned int GLenum;
typedef int GLint;
typedef int GLsizei;
typedef unsigned int GLuint;
typedef unsigned char GLboolean;
typedef char GLchar;
typedef float GLfloat;
typedef int GLbitfield;

struct gfe_window { int width, height; };

#define EGL_TRUE 1
#define EGL_FALSE 0
#define EGL_SUCCESS 0x3000
#define EGL_NONE 0x3038
#define EGL_CONTEXT_CLIENT_VERSION 0x3098
#define EGL_NATIVE_VISUAL_ID 0x302E
#define EGL_WIDTH 0x3057
#define EGL_HEIGHT 0x3058

/* EGL */
EGLDisplay eglGetDisplay(void *display_id);
EGLBoolean eglInitialize(EGLDisplay dpy, EGLint *major, EGLint *minor);
EGLBoolean eglTerminate(EGLDisplay dpy);
EGLBoolean eglChooseConfig(EGLDisplay dpy, const EGLint *attrib_list,
                           EGLConfig *configs, EGLint config_size, EGLint *num_config);
EGLBoolean eglGetConfigAttrib(EGLDisplay dpy, EGLConfig cfg, EGLint attr, EGLint *value);
EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig cfg,
                                  EGLNativeWindowType win, const EGLint *attrib_list);
EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig cfg, EGLContext share,
                            const EGLint *attrib_list);
EGLBoolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx);
EGLBoolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surf);
EGLBoolean eglDestroySurface(EGLDisplay dpy, EGLSurface surf);
EGLBoolean eglDestroyContext(EGLDisplay dpy, EGLContext ctx);
EGLBoolean eglBindAPI(EGLenum api);
EGLint eglGetError(void);
EGLint eglGetConfigs(EGLDisplay dpy, EGLConfig *configs, EGLint config_size, EGLint *num_config);
const char *eglQueryString(EGLDisplay dpy, EGLint name);

/* GLES2 */
GLuint glCreateShader(GLenum type);
void glShaderSource(GLuint shader, GLsizei count, const GLchar *const *string, const GLint *length);
void glCompileShader(GLuint shader);
GLuint glCreateProgram(void);
void glAttachShader(GLuint program, GLuint shader);
void glLinkProgram(GLuint program);
void glUseProgram(GLuint program);
void glGenTextures(GLsizei n, GLuint *textures);
void glBindTexture(GLenum target, GLuint texture);
void glTexImage2D(GLenum target, GLint level, GLint internalformat, GLsizei width,
                   GLsizei height, GLint border, GLenum format, GLenum type, const void *pixels);
void glClearColor(GLfloat r, GLfloat g, GLfloat b, GLfloat a);
void glClear(GLbitfield mask);
void glColor4f(GLfloat r, GLfloat g, GLfloat b, GLfloat a);
void glViewport(GLint x, GLint y, GLsizei w, GLsizei h);
void glDrawArrays(GLenum mode, GLint first, GLsizei count);
void glFinish(void);
GLenum glGetError(void);

#ifdef __cplusplus
}
#endif
#endif