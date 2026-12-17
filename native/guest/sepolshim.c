/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * sepolshim.so —— 把 SELinux 在客机里"关掉"
 *
 * 客机镜像里 init 之后的所有进程都会走 libselinux：检查 enforce、查 avc、
 * restorecon。容器里没有对应的策略库与内核支持，任何一次检查都可能变成
 * "Permission denied" 让服务直接退出。这里的做法是把这些入口一律回答
 * "permissive / 允许"，让客机按 ro.boot.selinux=permissive 的假设继续跑。
 *
 * 只影响本进程（LD_PRELOAD），不碰宿主。
 */
#define _GNU_SOURCE
#include <stdlib.h>
#include <string.h>
#include <errno.h>

int is_selinux_enabled(void) { return 0; }
int is_selinux_mls_enabled(void) { return 0; }

int security_getenforce(void) { return 0; }
int security_setenforce(int value) { (void)value; return 0; }
int selinux_getenforcemode(int *enforce)
{
    if (enforce) *enforce = 0;      /* SELINUX_DISABLE */
    return 0;
}

int selinux_check_access(const char *scon, const char *tcon, const char *tclass,
                         const char *perm, void *auditdata)
{
    (void)scon; (void)tcon; (void)tclass; (void)perm; (void)auditdata;
    return 0;
}

int selinux_check_passwd_access(int perms) { (void)perms; return 0; }
int checkPasswdAccess(int perms) { (void)perms; return 0; }

/* 让所有取 context 的调用拿到一个合法形状的字符串 */
static const char kCtx[] = "u:r:shell:s0";

int getcon(char **context)
{
    if (!context) return -EINVAL;
    *context = strdup(kCtx);
    return *context ? 0 : -ENOMEM;
}

int getcon_raw(char **context) { return getcon(context); }

int getpidcon(int pid, char **context) { (void)pid; return getcon(context); }
int getpeercon(int fd, char **context) { (void)fd; return getcon(context); }

int getfilecon(const char *path, char **context) { (void)path; return getcon(context); }
int lgetfilecon(const char *path, char **context) { (void)path; return getcon(context); }
int fgetfilecon(int fd, char **context) { (void)fd; return getcon(context); }

int setfilecon(const char *path, const char *context) { (void)path; (void)context; return 0; }
int lsetfilecon(const char *path, const char *context) { (void)path; (void)context; return 0; }
int fsetfilecon(int fd, const char *context) { (void)fd; (void)context; return 0; }

int setcon(const char *context) { (void)context; return 0; }
int setexeccon(const char *context) { (void)context; return 0; }
int setfscreatecon(const char *context) { (void)context; return 0; }

int selinux_restorecon(const char *path, unsigned int flags) { (void)path; (void)flags; return 0; }
int selinux_restorecon_export(const char *path, unsigned int flags,
                              int (*cb)(void *), void *data)
{
    (void)path; (void)flags; (void)cb; (void)data;
    return 0;
}

void selinux_set_callback(int type, void *callback) { (void)type; (void)callback; }
int selinux_init_load_policy(void *enforce) { if (enforce) *(int *)enforce = 0; return 0; }
