/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * magiskctl —— 客机内的 Magisk 兼容层管理工具（主机侧实现，跑在 box root 上）
 *
 * 容器路线没有 magiskd、没有 mount namespace、也不该有 suid 二进制，
 * 所以这里把 Magisk 的"可观察行为"按目录约定重建出来：
 *
 *   <root>/data/adb/magisk/                  框架自身（config、su 策略、日志）
 *   <root>/data/adb/modules/<id>/            已启用模块
 *        module.prop                         元信息（id/name/version/author/description）
 *        disable                             存在 = 已禁用
 *        remove                              存在 = 下次启动时删除
 *        system|vendor|product|system_ext/   要叠加到 rootfs 的文件树
 *        post-fs-data.sh / service.sh        启动脚本（由 andbox-init 调用）
 *   <root>/data/adb/modules_update/<id>/     待更新
 *   <root>/data/adb/post-fs-data.d/*.sh      全局启动脚本
 *   <root>/data/adb/service.d/*.sh
 *
 * 用法
 *   magiskctl init    <root>
 *   magiskctl list    <root>
 *   magiskctl enable  <root> <id>
 *   magiskctl disable <root> <id>
 *   magiskctl remove  <root> <id>
 *   magiskctl apply   <root>            把启用模块的文件叠加进 rootfs（符号链接方式）
 *   magiskctl su      <root> [命令...]   guest su 垫片
 *   magiskctl policy  <root> allow|deny <uid|pkg>
 *   magiskctl status  <root>
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <dirent.h>
#include <errno.h>
#include <sys/stat.h>
#include <sys/types.h>

static int mkdir_p(const char *path)
{
    char buf[1024];
    snprintf(buf, sizeof(buf), "%s", path);
    for (char *p = buf + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        if (mkdir(buf, 0755) != 0 && errno != EEXIST) return -1;
        *p = '/';
    }
    if (mkdir(buf, 0755) != 0 && errno != EEXIST) return -1;
    return 0;
}

static int exists(const char *p) { struct stat st; return stat(p, &st) == 0; }

static int read_prop(const char *dir, const char *key, char *out, size_t n)
{
    char path[1200];
    snprintf(path, sizeof(path), "%s/module.prop", dir);
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    size_t kl = strlen(key);
    char line[1024];
    int got = -1;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, key, kl) == 0 && line[kl] == '=') {
            char *v = line + kl + 1;
            char *nl = strchr(v, '\n');
            if (nl) *nl = 0;
            snprintf(out, n, "%s", v);
            got = 0;
            break;
        }
    }
    fclose(f);
    return got;
}

static int modules_dirs(const char *root, char out[][512], int max)
{
    char dir[1200];
    snprintf(dir, sizeof(dir), "%s/data/adb/modules", root);
    DIR *d = opendir(dir);
    if (!d) return 0;
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d)) && n < max) {
        if (e->d_name[0] == '.') continue;
        char p[1600];
        snprintf(p, sizeof(p), "%s/%s", dir, e->d_name);
        struct stat st;
        if (stat(p, &st) || !S_ISDIR(st.st_mode)) continue;
        snprintf(out[n], 512, "%s", e->d_name);
        n++;
    }
    closedir(d);
    return n;
}

static int cmd_init(const char *root)
{
    static const char *dirs[] = {
        "", "/data", "/data/adb", "/data/adb/magisk", "/data/adb/magisk/.core",
        "/data/adb/modules", "/data/adb/modules_update",
        "/data/adb/post-fs-data.d", "/data/adb/service.d",
        "/data/local/tmp", "/sbin", "/system/etc/init",
    };
    char p[1400];
    for (size_t i = 0; i < sizeof(dirs) / sizeof(dirs[0]); i++) {
        snprintf(p, sizeof(p), "%s%s", root, dirs[i]);
        if (mkdir_p(p) != 0) { fprintf(stderr, "mkdir %s: %s\n", p, strerror(errno)); return 1; }
    }
    snprintf(p, sizeof(p), "%s/data/adb/magisk/config", root);
    if (!exists(p)) {
        FILE *f = fopen(p, "w");
        if (f) {
            fprintf(f, "MAGISK_VER=ortui-guest\n");
            fprintf(f, "MAGISK_VER_CODE=27000\n");
            fprintf(f, "KEEPVERITY=true\nKEEPFORCEENCRYPT=true\n");
            fprintf(f, "RECOVERYMODE=false\n");
            fclose(f);
        }
    }
    snprintf(p, sizeof(p), "%s/data/adb/magisk/su_policy", root);
    if (!exists(p)) {
        FILE *f = fopen(p, "w");
        if (f) { fprintf(f, "# 默认策略：allow 或 deny\nallow\n"); fclose(f); }
    }
    printf("magisk init ok: %s\n", root);
    return 0;
}

static int cmd_list(const char *root)
{
    static char ids[64][512];
    int n = modules_dirs(root, ids, 64);
    printf("modules: %d\n", n);
    for (int i = 0; i < n; i++) {
        char dir[1800];
        snprintf(dir, sizeof(dir), "%s/data/adb/modules/%s", root, ids[i]);
        char name[256] = "", ver[128] = "", author[128] = "";
        read_prop(dir, "name", name, sizeof(name));
        read_prop(dir, "version", ver, sizeof(ver));
        read_prop(dir, "author", author, sizeof(author));
        char dpath[1900], rpath[1900];
        snprintf(dpath, sizeof(dpath), "%s/disable", dir);
        snprintf(rpath, sizeof(rpath), "%s/remove", dir);
        const char *state = exists(rpath) ? "REMOVE" : (exists(dpath) ? "disabled" : "enabled");
        printf("%-24s %-8s %-28s %s%s%s\n", ids[i], state,
               name[0] ? name : "(no name)", ver,
               author[0] ? " by " : "", author);
    }
    return 0;
}

static int touch_file(const char *root, const char *id, const char *fname, int on)
{
    char p[2000];
    snprintf(p, sizeof(p), "%s/data/adb/modules/%s/%s", root, id, fname);
    if (on) {
        FILE *f = fopen(p, "w");
        if (!f) { fprintf(stderr, "无法创建 %s: %s\n", p, strerror(errno)); return 1; }
        fclose(f);
        return 0;
    }
    if (unlink(p) != 0 && errno != ENOENT) { fprintf(stderr, "删除 %s: %s\n", p, strerror(errno)); return 1; }
    return 0;
}

/* 把模块里的 system/ 等目录叠加到 rootfs：
   容器里没有 overlayfs，采用"目标不存在则建符号链接"的最小侵入方式，
   已有文件不覆盖（贴近 Magisk 的 overlay 语义：模块优先，但这里保守处理）。 */
static int overlay_tree(const char *src, const char *dst, int *linked, int *skipped)
{
    DIR *d = opendir(src);
    if (!d) return 0;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        char s[2000], t[2000];
        snprintf(s, sizeof(s), "%s/%s", src, e->d_name);
        snprintf(t, sizeof(t), "%s/%s", dst, e->d_name);
        struct stat st;
        if (stat(s, &st)) continue;
        if (S_ISDIR(st.st_mode)) {
            if (!exists(t)) mkdir_p(t);
            overlay_tree(s, t, linked, skipped);
        } else if (S_ISLNK(st.st_mode)) {
            char buf[2000];
            ssize_t n = readlink(s, buf, sizeof(buf) - 1);
            if (n <= 0) continue;
            buf[n] = 0;
            if (!exists(t)) {
                mkdir_p(dst);
                if (symlink(buf, t) == 0) (*linked)++; else (*skipped)++;
            } else (*skipped)++;
        } else {
            if (exists(t)) { (*skipped)++; continue; }
            mkdir_p(dst);
            if (symlink(s, t) == 0) (*linked)++; else (*skipped)++;
        }
    }
    closedir(d);
    return 0;
}

static int cmd_apply(const char *root)
{
    static char ids[64][512];
    int n = modules_dirs(root, ids, 64);
    int linked = 0, skipped = 0, applied = 0;
    static const char *subs[] = { "system", "vendor", "product", "system_ext", "odm" };
    for (int i = 0; i < n; i++) {
        char dir[1800], dpath[1900];
        snprintf(dir, sizeof(dir), "%s/data/adb/modules/%s", root, ids[i]);
        snprintf(dpath, sizeof(dpath), "%s/disable", dir);
        if (exists(dpath)) continue;
        for (size_t k = 0; k < sizeof(subs) / sizeof(subs[0]); k++) {
            char src[1900], dst[1900];
            snprintf(src, sizeof(src), "%s/%s", dir, subs[k]);
            if (!exists(src)) continue;
            snprintf(dst, sizeof(dst), "%s/%s", root, subs[k]);
            overlay_tree(src, dst, &linked, &skipped);
        }
        applied++;
    }
    printf("apply: %d 模块生效, 新增链接 %d, 跳过 %d\n", applied, linked, skipped);
    return 0;
}

static int cmd_su(const char *root, int argc, char **argv)
{
    char pol[300];
    snprintf(pol, sizeof(pol), "%s/data/adb/magisk/su_policy", root);
    char policy[32] = "allow";
    FILE *f = fopen(pol, "r");
    if (f) {
        char line[64];
        while (fgets(line, sizeof(line), f)) {
            if (line[0] == '#') continue;
            char *nl = strchr(line, '\n');
            if (nl) *nl = 0;
            if (line[0]) { snprintf(policy, sizeof(policy), "%s", line); break; }
        }
        fclose(f);
    }
    if (strcmp(policy, "allow") != 0) {
        fprintf(stderr, "su: 策略为 %s，拒绝提权\n", policy);
        return 1;
    }
    if (argc <= 0) {
        printf("# ortui guest su (uid 0 shell)\n");
        return 0;
    }
    /* 容器内本来就已经是 root，su 只是把命令代跑一遍 */
    execvp(argv[0], argv);
    fprintf(stderr, "su: 执行 %s 失败: %s\n", argv[0], strerror(errno));
    return 127;
}

static int cmd_policy(const char *root, const char *act, const char *who)
{
    char p[400];
    snprintf(p, sizeof(p), "%s/data/adb/magisk/su_policy", root);
    FILE *f = fopen(p, "w");
    if (!f) { fprintf(stderr, "写 %s 失败: %s\n", p, strerror(errno)); return 1; }
    fprintf(f, "# %s 由 magiskctl policy 设置\n%s\n", who ? who : "-", act);
    fclose(f);
    printf("su policy = %s\n", act);
    return 0;
}

static int cmd_status(const char *root)
{
    char p[500];
    snprintf(p, sizeof(p), "%s/data/adb/magisk/config", root);
    printf("root      : %s\n", root);
    printf("framework : %s\n", exists(p) ? "已初始化" : "未初始化");
    static char ids[64][512];
    int n = modules_dirs(root, ids, 64), en = 0;
    for (int i = 0; i < n; i++) {
        char d[1900];
        snprintf(d, sizeof(d), "%s/data/adb/modules/%s/disable", root, ids[i]);
        if (!exists(d)) en++;
    }
    printf("modules   : %d 个（启用 %d）\n", n, en);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr,
                "用法:\n"
                "  magiskctl init    <root>\n"
                "  magiskctl list    <root>\n"
                "  magiskctl enable  <root> <id>\n"
                "  magiskctl disable <root> <id>\n"
                "  magiskctl remove  <root> <id>\n"
                "  magiskctl apply   <root>\n"
                "  magiskctl su      <root> [命令...]\n"
                "  magiskctl policy  <root> allow|deny\n"
                "  magiskctl status  <root>\n");
        return 2;
    }
    const char *cmd = argv[1], *root = argv[2];
    if (!strcmp(cmd, "init")) return cmd_init(root);
    if (!strcmp(cmd, "list")) return cmd_list(root);
    if (!strcmp(cmd, "apply")) return cmd_apply(root);
    if (!strcmp(cmd, "status")) return cmd_status(root);
    if (!strcmp(cmd, "enable") || !strcmp(cmd, "disable") || !strcmp(cmd, "remove")) {
        if (argc < 4) { fprintf(stderr, "%s 需要 <id>\n", cmd); return 2; }
        const char *id = argv[3];
        if (!strcmp(cmd, "enable")) return touch_file(root, id, "disable", 0);
        if (!strcmp(cmd, "disable")) return touch_file(root, id, "disable", 1);
        return touch_file(root, id, "remove", 1);
    }
    if (!strcmp(cmd, "su")) return cmd_su(root, argc - 3, argv + 3);
    if (!strcmp(cmd, "policy")) {
        if (argc < 4) { fprintf(stderr, "policy 需要 allow|deny\n"); return 2; }
        return cmd_policy(root, argv[3], argc > 4 ? argv[4] : NULL);
    }
    fprintf(stderr, "未知子命令: %s\n", cmd);
    return 2;
}
