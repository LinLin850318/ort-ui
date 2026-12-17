/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * propsvc —— 客机属性服务（容器版）
 *
 * 真 Android 的属性是一条共享内存（/dev/__properties__）+ 一个 socket，
 * libc 直接按 bionic 的 trie 布局解析。容器里既没有权限建设备节点，
 * 也不可能让宿主 libc 去认客机的布局，所以这里做两件事：
 *
 *   1. 一份自有格式的属性库（ORTP），落在 <root>/dev/__properties__
 *   2. propshim.so 在客机进程里拦截 __system_property_get/find/read/set，
 *      直接读这份库——不依赖 bionic 内部布局，也不会混到宿主属性
 *
 * 格式：magic(4) version(4) count(4) 之后 count 条 [u32 nlen][u32 vlen][name][value]
 *
 * 用法：
 *   propsvc init  <root>
 *   propsvc get   <root> <name>
 *   propsvc set   <root> <name> <value>
 *   propsvc list  <root>
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/stat.h>

#define ORTP_MAGIC 0x5054524f   /* 'ORTP' */
#define ORTP_VERSION 1
#define MAX_PROPS 512
#define MAX_NAME 64
#define MAX_VALUE 128

typedef struct { char name[MAX_NAME]; char value[MAX_VALUE]; } prop_t;

static int load(const char *root, prop_t *out, int *count)
{
    char path[1024];
    snprintf(path, sizeof(path), "%s/dev/__properties__", root);
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    unsigned int magic = 0, ver = 0, n = 0;
    if (fread(&magic, 4, 1, f) != 1 || fread(&ver, 4, 1, f) != 1 || fread(&n, 4, 1, f) != 1) { fclose(f); return -1; }
    if (magic != ORTP_MAGIC || n > MAX_PROPS) { fclose(f); return -1; }
    *count = (int)n;
    for (unsigned int i = 0; i < n; i++) {
        unsigned int nl = 0, vl = 0;
        if (fread(&nl, 4, 1, f) != 1 || fread(&vl, 4, 1, f) != 1) break;
        if (nl >= MAX_NAME || vl >= MAX_VALUE) break;
        if (fread(out[i].name, 1, nl, f) != nl) break;
        out[i].name[nl] = 0;
        if (fread(out[i].value, 1, vl, f) != vl) break;
        out[i].value[vl] = 0;
    }
    fclose(f);
    return 0;
}

static int save(const char *root, prop_t *p, int count)
{
    char path[1024];
    snprintf(path, sizeof(path), "%s/dev/__properties__", root);
    char dir[1024];
    snprintf(dir, sizeof(dir), "%s/dev", root);
    mkdir(dir, 0777);
    FILE *f = fopen(path, "wb");
    if (!f) { fprintf(stderr, "写 %s 失败: %s\n", path, strerror(errno)); return -1; }
    unsigned int magic = ORTP_MAGIC, ver = ORTP_VERSION, n = (unsigned int)count;
    fwrite(&magic, 4, 1, f); fwrite(&ver, 4, 1, f); fwrite(&n, 4, 1, f);
    for (int i = 0; i < count; i++) {
        unsigned int nl = (unsigned int)strlen(p[i].name), vl = (unsigned int)strlen(p[i].value);
        fwrite(&nl, 4, 1, f); fwrite(&vl, 4, 1, f);
        fwrite(p[i].name, 1, nl, f); fwrite(p[i].value, 1, vl, f);
    }
    fclose(f);
    return 0;
}

static int find_idx(prop_t *p, int n, const char *name)
{
    for (int i = 0; i < n; i++) if (!strcmp(p[i].name, name)) return i;
    return -1;
}

static void seed(prop_t *p, int *n)
{
    struct { const char *k, *v; } defs[] = {
        {"ro.build.version.sdk", "33"},
        {"ro.build.version.release", "13"},
        {"ro.build.type", "userdebug"},
        {"ro.debuggable", "1"},
        {"ro.secure", "0"},
        {"ro.product.model", "ORT-UI Guest"},
        {"ro.product.device", "ortui"},
        {"ro.product.name", "ortui_guest"},
        {"ro.product.manufacturer", "ORT-UI"},
        {"ro.hardware", "ortui"},
        {"ro.boot.hardware", "ortui"},
        {"ro.sf.lcd_density", "420"},
        {"ro.zygote", "zygote64"},
        {"persist.sys.timezone", "Asia/Shanghai"},
        {"persist.sys.language", "zh"},
        {"persist.sys.country", "CN"},
        {"sys.boot_completed", "0"},
        {"init.svc.zygote", "stopped"},
        {"ro.apex.updatable", "false"},
        {"ro.kernel.qemu", "0"},
        {"ro.boot.selinux", "permissive"},
        {"ro.build.selinux", "0"},
    };
    for (size_t i = 0; i < sizeof(defs) / sizeof(defs[0]); i++) {
        if (find_idx(p, *n, defs[i].k) >= 0) continue;
        snprintf(p[*n].name, MAX_NAME, "%s", defs[i].k);
        snprintf(p[*n].value, MAX_VALUE, "%s", defs[i].v);
        (*n)++;
    }
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "用法: propsvc init|list <root> | propsvc get <root> <name> | propsvc set <root> <name> <value>\n");
        return 2;
    }
    prop_t props[MAX_PROPS];
    int n = 0;
    int existed = load(argv[2], props, &n) == 0;
    const char *cmd = argv[1];

    if (!strcmp(cmd, "init")) {
        seed(props, &n);
        if (save(argv[2], props, n) != 0) return 1;
        printf("属性库就绪：%d 条%s\n", n, existed ? "（保留原有）" : "");
        return 0;
    }
    if (!existed) { fprintf(stderr, "属性库不存在，先跑 propsvc init\n"); return 1; }
    if (!strcmp(cmd, "list")) {
        for (int i = 0; i < n; i++) printf("%s=%s\n", props[i].name, props[i].value);
        return 0;
    }
    if (!strcmp(cmd, "get")) {
        if (argc < 4) return 2;
        int i = find_idx(props, n, argv[3]);
        if (i < 0) return 1;
        printf("%s\n", props[i].value);
        return 0;
    }
    if (!strcmp(cmd, "set")) {
        if (argc < 5) return 2;
        int i = find_idx(props, n, argv[3]);
        if (i < 0) {
            if (n >= MAX_PROPS) { fprintf(stderr, "属性条数已满\n"); return 1; }
            i = n++;
            snprintf(props[i].name, MAX_NAME, "%s", argv[3]);
        }
        snprintf(props[i].value, MAX_VALUE, "%s", argv[4]);
        if (save(argv[2], props, n) != 0) return 1;
        printf("%s=%s\n", props[i].name, props[i].value);
        return 0;
    }
    fprintf(stderr, "未知子命令 %s\n", cmd);
    return 2;
}
