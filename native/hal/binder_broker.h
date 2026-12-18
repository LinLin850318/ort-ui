/* SPDX-License-Identifier: LGPL-3.0-or-later */
#ifndef ORTUI_BINDER_BROKER_H
#define ORTUI_BINDER_BROKER_H
#include <stdint.h>
#include <stddef.h>

#define BINDER_BROKER_MAX_SERVICES 64
#define BINDER_STATUS_OK           0
#define BINDER_STATUS_BAD_HANDLE   (-1)

/* 服务实现：in/out 是裸 Parcel 负载，返回 0 表示成功 */
typedef int32_t (*ortui_binder_fn)(void *user, uint32_t code,
                                   const void *in, size_t in_size,
                                   void *out, size_t *out_size);

int   ortui_binder_register(const char *name, ortui_binder_fn fn, void *user);
int   ortui_binder_unregister(const char *name);
int   ortui_binder_handle_of(const char *name);
int32_t ortui_binder_call(uint32_t handle, uint32_t code,
                          const void *in, size_t in_size,
                          void *out, size_t *out_size);

/* BINDER_WRITE_READ 的翻译入口；bwr 指向 binder_write_read_t（布局见 .c） */
int ortui_binder_translate_write_read(void *bwr);

#endif