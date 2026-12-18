/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef ORTUI_XPHOOK_H
#define ORTUI_XPHOOK_H
/* 返回 trampoline（调用它就等于调原函数）；失败返回 NULL */
void *xp_hook(void *target, void *detour);
int   xp_unhook(void *target);
int   xp_active(void *target);
int   xp_count(void);
#endif
