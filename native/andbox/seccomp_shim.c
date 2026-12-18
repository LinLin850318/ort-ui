/* SPDX-License-Identifier: GPL-3.0-or-later */
/* libseccompshim.so —— 预载进客机服务，给它们装 SIGSYS 自愈。
 *
 * app 域的 seccomp 会直接杀掉调用了"未允许"系统调用的进程（SIGSYS，
 * rc=159）。zygote / surfaceflinger / mediaserver 这些原生程序里总有一
 * 两条会踩到，一踩就整条服务消失，界面上只看到"某个服务没起来"。
 * 这里只做一件事：把被拦的调用变成 -ENOSYS 并记录编号，让服务活下来。
 */
#include "seccomp_guard.h"

__attribute__((constructor)) static void ortui_seccomp_boot(void)
{
    seccomp_guard_install();
}
