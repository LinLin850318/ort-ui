/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * propshim.so —— 客机进程里的属性拦截层
 *
 * 真 Android 的 libc 会 mmap /dev/__properties__ 并按 bionic 的 trie 解析。
 * 容器里那份文件是我们自己的格式（见 propsvc.c），所以这里把 libc 导出的
 * 属性 API 全部接过来，直接读我们的库：
 *     __system_property_get / __system_property_find / __system_property_read / __system_property_set
 *
 * 用法：LD_PRELOAD=/system/lib64/libpropshim.so
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>

#define ORTP_MAGIC 0x5054524f
#define MAX_NAME 64
#define MAX_VALUE 128
#define DEFAULT_PATH "/dev/__properties__"

/* 客机里 /dev/__properties__ 会被 nexec 重写进盒根；
   宿主自检时用 ORTUI_PROPS 指过去 */
static const char *props_path(void)
{
    const char *e = getenv("ORTUI_PROPS");
    return (e && *e) ? e : DEFAULT_PATH;
}

typedef struct { char name[MAX_NAME]; char value[MAX_VALUE]; } prop_t;

/* 我们自己的 prop_info：客机只会把它原样传回 __system_property_read */
typedef struct { char name[MAX_NAME]; char value[MAX_VALUE]; } ortui_prop_info;

static int load_all(prop_t *out, int max)
{
    int fd = open(props_path(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    unsigned int hdr[3] = {0, 0, 0};
    if (read(fd, hdr, sizeof hdr) != (ssize_t)sizeof hdr) { close(fd); return -1; }
    if (hdr[0] != ORTP_MAGIC || hdr[2] > (unsigned)max) { close(fd); return -1; }
    int n = (int)hdr[2];
    for (int i = 0; i < n; i++) {
        unsigned int nl = 0, vl = 0;
        if (read(fd, &nl, 4) != 4 || read(fd, &vl, 4) != 4) { n = i; break; }
        if (nl >= MAX_NAME || vl >= MAX_VALUE) { n = i; break; }
        if (read(fd, out[i].name, nl) != (ssize_t)nl) { n = i; break; }
        out[i].name[nl] = 0;
        if (read(fd, out[i].value, vl) != (ssize_t)vl) { n = i; break; }
        out[i].value[vl] = 0;
    }
    close(fd);
    return n;
}

static prop_t g_cache[512];
static int g_cached = -1;
static ortui_prop_info g_hit;

static void ensure(void)
{
    if (g_cached < 0) g_cached = load_all(g_cache, 512);
}

int __system_property_get(const char *name, char *value)
{
    if (!name || !value) return 0;
    ensure();
    for (int i = 0; i < g_cached; i++) {
        if (!strcmp(g_cache[i].name, name)) {
            size_t l = strlen(g_cache[i].value);
            if (l > 91) l = 91;
            memcpy(value, g_cache[i].value, l);
            value[l] = 0;
            return (int)l;
        }
    }
    value[0] = 0;
    return 0;
}

const void *__system_property_find(const char *name)
{
    if (!name) return NULL;
    ensure();
    for (int i = 0; i < g_cached; i++) {
        if (!strcmp(g_cache[i].name, name)) {
            snprintf(g_hit.name, sizeof g_hit.name, "%s", g_cache[i].name);
            snprintf(g_hit.value, sizeof g_hit.value, "%s", g_cache[i].value);
            return &g_hit;
        }
    }
    return NULL;
}

int __system_property_read(const void *pi, char *name, char *value)
{
    if (!pi) return 0;
    const ortui_prop_info *p = (const ortui_prop_info *)pi;
    if (name) { strncpy(name, p->name, MAX_NAME - 1); name[MAX_NAME - 1] = 0; }
    if (value) { strncpy(value, p->value, 91); value[91] = 0; }
    return (int)strlen(p->value);
}

int __system_property_set(const char *key, const char *value)
{
    if (!key) return -1;
    prop_t all[512];
    int n = load_all(all, 512);
    if (n < 0) n = 0;
    int idx = -1;
    for (int i = 0; i < n; i++) if (!strcmp(all[i].name, key)) { idx = i; break; }
    if (idx < 0) {
        if (n >= 512) return -1;
        idx = n++;
        snprintf(all[idx].name, MAX_NAME, "%s", key);
    }
    snprintf(all[idx].value, MAX_VALUE, "%s", value ? value : "");
    /* 写回：直接改写同一份文件 */
    int fd = open(props_path(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (fd < 0) return -1;
    unsigned int hdr[3] = { ORTP_MAGIC, 1, (unsigned)n };
    if (write(fd, hdr, sizeof hdr) != (ssize_t)sizeof hdr) { close(fd); return -1; }
    for (int i = 0; i < n; i++) {
        unsigned int nl = (unsigned)strlen(all[i].name), vl = (unsigned)strlen(all[i].value);
        write(fd, &nl, 4); write(fd, &vl, 4);
        write(fd, all[i].name, nl); write(fd, all[i].value, vl);
    }
    close(fd);
    g_cached = -1;      /* 下次重新加载 */
    return 0;
}

/* 有些代码用这两个遍历/序号接口，给个空实现避免符号缺失 */
unsigned int __system_property_serial(const void *pi) { (void)pi; return 1; }
int __system_property_wait_any(unsigned int serial) { (void)serial; return 1; }
