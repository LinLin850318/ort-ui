/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * ldcfg —— 客机链接器命名空间配置生成器（对标 AndVM 的 linker_namespace_compat）。
 *
 * 普通应用没有 mount 权限，客机没法用自己的 linkerconfig 去挂 /apex、/system_ext…
 * 这里直接扫盒子里的实际目录布局，生成一份完整的 ld.config.txt：
 *   - dir.<分区> = <root 内相对路径>（Android 12+ 的目录重定向语法）
 *   - [system] / [system_ext] / [product] / [vendor] / [odm] 各一个 section，
 *     default 命名空间带 lib64、lib64/hw、lib64/vndk 搜索与 permitted 路径；
 *   - system 与 vendor 互相 link，vendor 的 sphal 命名空间只暴露 vendor 库；
 *   - 每个 /apex/<包>/lib64 存在的 apex 包生成一个 [apex/<包>] section。
 * 另可选生成 <root>/apex/apex-info-list.xml（--apex-info），让客机里读 apex-info-list
 * 的组件有一份合法的活动 APEX 清单。
 *
 * 用法：ldcfg <盒子根> [--out <路径>] [--apex-info] [--print]
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dirent.h>
#include <sys/stat.h>
#include <unistd.h>
#include <errno.h>

struct part { const char *name, *rel; int present; };

static struct part kParts[] = {
    { "system", "system", 0 },
    { "system_ext", "system_ext", 0 },
    { "product", "product", 0 },
    { "vendor", "vendor", 0 },
    { "odm", "odm", 0 },
};

static int is_dir(const char *root, const char *rel)
{
    char p[4096];
    snprintf(p, sizeof p, "%s/%s", root, rel);
    struct stat st;
    return stat(p, &st) == 0 && S_ISDIR(st.st_mode);
}

static int is_file(const char *root, const char *rel)
{
    char p[4096];
    snprintf(p, sizeof p, "%s/%s", root, rel);
    struct stat st;
    return stat(p, &st) == 0 && S_ISREG(st.st_mode);
}

static void emit_ns(FILE *o, const char *sec, const char *ns, const char *root,
                    const char *a, const char *b, const char *c)
{
    /* 收集实际存在的搜索路径 */
    char sp[2048] = "";
    const char *cand[3] = { a, b, c };
    for (int i = 0; i < 3; i++) {
        if (!cand[i]) continue;
        if (!is_dir(root, cand[i])) continue;
        if (*sp) strncat(sp, ":", sizeof sp - strlen(sp) - 1);
        strncat(sp, "/", sizeof sp - strlen(sp) - 1);
        strncat(sp, cand[i], sizeof sp - strlen(sp) - 1);
    }
    if (!*sp) {
        /* 没 lib64 就退到 lib（32 位布局或精简盒子） */
        if (is_dir(root, a ? a : "")) {
            snprintf(sp, sizeof sp, "/%s", a);
        }
    }
    (void)sec; (void)ns;
    if (*sp) fprintf(o, "namespace.%s.search.paths = %s\n", ns, sp);
}

static void emit_section(FILE *o, const char *root, const struct part *p)
{
    char lib[256], hw[256], vndk[256];
    snprintf(lib, sizeof lib, "%s/lib64", p->rel);
    snprintf(hw, sizeof hw, "%s/lib64/hw", p->rel);
    snprintf(vndk, sizeof vndk, "%s/lib64/vndk", p->rel);
    fprintf(o, "\n[%s]\n", p->name);
    fprintf(o, "namespace.default.isolated = false\n");
    emit_ns(o, p->name, "default", root, lib, hw, vndk);
    if (is_dir(root, p->rel))
        fprintf(o, "namespace.default.permitted.paths = /%s\n", p->rel);
    if (!strcmp(p->name, "vendor")) {
        fprintf(o, "namespace.sphal.isolated = true\n");
        emit_ns(o, p->name, "sphal", root, lib, hw, NULL);
        if (is_dir(root, p->rel))
            fprintf(o, "namespace.sphal.permitted.paths = /%s\n", p->rel);
        fprintf(o, "namespace.sphal.visible = true\n");
        fprintf(o, "namespace.default.links = sphal\n");
        fprintf(o, "namespace.default.link.sphal.shared_libs = *\n");
        fprintf(o, "namespace.default.link.sphal.allow_all_shared_libs = true\n");
    } else if (!strcmp(p->name, "system")) {
        /* system 域看到 vendor 的 sphal：/vendor/lib64 里的 HAL 依赖 */
        if (is_dir(root, "vendor")) {
            fprintf(o, "namespace.sphal.isolated = true\n");
            emit_ns(o, p->name, "sphal", root, "vendor/lib64", "vendor/lib64/hw", NULL);
            fprintf(o, "namespace.sphal.permitted.paths = /vendor\n");
            fprintf(o, "namespace.sphal.visible = true\n");
            fprintf(o, "namespace.default.links = sphal\n");
            fprintf(o, "namespace.default.link.sphal.shared_libs = *\n");
            fprintf(o, "namespace.default.link.sphal.allow_all_shared_libs = true\n");
        }
    }
}

static void emit_apex_section(FILE *o, const char *root, const char *pkg)
{
    char l64[512], pdir[512];
    snprintf(l64, sizeof l64, "apex/%s/lib64", pkg);
    snprintf(pdir, sizeof pdir, "apex/%s", pkg);
    if (!is_dir(root, l64)) return;
    fprintf(o, "\n[apex/%s]\n", pkg);
    fprintf(o, "namespace.default.isolated = true\n");
    fprintf(o, "namespace.default.search.paths = /apex/%s/lib64\n", pkg);
    if (is_dir(root, "system/lib64"))
        fprintf(o, "namespace.default.search.paths += :/system/lib64\n");
    fprintf(o, "namespace.default.permitted.paths = /apex/%s:/system/lib64\n", pkg);
    (void)pdir;
}

static int count_apex(const char *root)
{
    char dir[4096];
    snprintf(dir, sizeof dir, "%s/apex", root);
    DIR *d = opendir(dir);
    if (!d) return 0;
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (e->d_name[0] == '.') continue;
        char rel[512];
        snprintf(rel, sizeof rel, "apex/%s/lib64", e->d_name);
        if (is_dir(root, rel)) n++;
    }
    closedir(d);
    return n;
}

static void xml_esc(const char *in, char *out, size_t cap)
{
    size_t j = 0;
    for (const char *p = in; *p && j + 6 < cap; p++) {
        if (*p == '&') { memcpy(out + j, "&amp;", 5); j += 5; }
        else if (*p == '<') { memcpy(out + j, "&lt;", 4); j += 4; }
        else if (*p == '"') { memcpy(out + j, "&quot;", 6); j += 6; }
        else out[j++] = *p;
    }
    out[j] = 0;
}

static int write_apex_info(const char *root, FILE *o)
{
    char path[4096];
    snprintf(path, sizeof path, "%s/apex/apex-info-list.xml", root);
    FILE *f = fopen(path, "w");
    if (!f) { fprintf(stderr, "写不了 %s: %s\n", path, strerror(errno)); return -1; }
    fputs("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<apex-info-list>\n", f);
    /* 1) 已解开的 /apex/<pkg> 目录 */
    char dir[4096];
    snprintf(dir, sizeof dir, "%s/apex", root);
    DIR *d = opendir(dir);
    int count = 0;
    if (d) {
        struct dirent *e;
        while ((e = readdir(d))) {
            if (e->d_name[0] == '.') continue;
            char rel[512];
            snprintf(rel, sizeof rel, "apex/%s", e->d_name);
            if (!is_dir(root, rel)) continue;
            char mg[512];
            snprintf(mg, sizeof mg, "%s/apex_manifest.json", rel);
            /* 清单里读 packageName，读不到就用目录名 */
            char name[256] = "";
            char mpath[4096];
            snprintf(mpath, sizeof mpath, "%s/%s", root, mg);
            FILE *mf = fopen(mpath, "r");
            if (mf) {
                char buf[4096];
                size_t n = fread(buf, 1, sizeof buf - 1, mf);
                buf[n] = 0;
                fclose(mf);
                char *k = strstr(buf, "\"packageName\"");
                if (k) {
                    char *q = strchr(k + 13, '"');
                    if (q) {
                        char *q2 = strchr(q + 1, '"');
                        if (q2 && (size_t)(q2 - q - 1) < sizeof name) {
                            memcpy(name, q + 1, (size_t)(q2 - q - 1));
                            name[q2 - q - 1] = 0;
                        }
                    }
                }
            }
            if (!name[0]) snprintf(name, sizeof name, "%s", e->d_name);
            char ename[512];
            xml_esc(name, ename, sizeof ename);
            fprintf(f, "  <apex-info moduleName=\"%s\" modulePath=\"/system/apex/%s.apex\" "
                       "versionCode=\"0\" versionName=\"\" isFactory=\"true\" isActive=\"true\" "
                       "mountPoint=\"/apex/%s\"/>\n", ename, ename, e->d_name);
            count++;
        }
        closedir(d);
    }
    fputs("</apex-info-list>\n", f);
    fclose(f);
    if (o) fprintf(o, "apex-info-list.xml：%d 条活动 APEX\n", count);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: %s <盒子根> [--out <路径>] [--apex-info] [--print]\n", argv[0]);
        return 2;
    }
    const char *root = argv[1];
    const char *out = NULL;
    int apex_info = 0, print = 0;
    for (int i = 2; i < argc; i++) {
        if (strcmp(argv[i], "--out") == 0 && i + 1 < argc) out = argv[++i];
        else if (strcmp(argv[i], "--apex-info") == 0) apex_info = 1;
        else if (strcmp(argv[i], "--print") == 0) print = 1;
    }
    if (!is_dir(root, "system")) {
        fprintf(stderr, "盒子根 %s 下没有 system/，不是客机根\n", root);
        return 1;
    }
    for (size_t i = 0; i < sizeof kParts / sizeof kParts[0]; i++)
        kParts[i].present = is_dir(root, kParts[i].rel);

    char tmp[4224];
    const char *target = out;
    if (!target) {
        snprintf(tmp, sizeof tmp, "%s/linkerconfig/ld.config.txt", root);
        target = tmp;
    }
    /* 保证输出目录存在 */
    char dirbuf[4224];
    snprintf(dirbuf, sizeof dirbuf, "%s", target);
    char *slash = strrchr(dirbuf, '/');
    if (slash) { *slash = 0; mkdir(dirbuf, 0755); }

    FILE *o = fopen(target, "w");
    if (!o) { fprintf(stderr, "写不了 %s: %s\n", target, strerror(errno)); return 1; }

    fputs("# generated by ldcfg (ORT-UI 容器路线)\n", o);
    /* dir.<part> 指向盒子里的真实相对位置。客机看见的是 /system，所以重定向目标
     * 写相对盒子根的 "system/bin" 一类路径；宿主侧由 sentry/nexec 把 /system
     * 改写成 <root>/system，这一行保证 linker 自己算 dir 时也对得上。 */
    for (size_t i = 0; i < sizeof kParts / sizeof kParts[0]; i++) {
        if (!kParts[i].present) continue;
        fprintf(o, "dir.%s = /%s/bin\n", kParts[i].name, kParts[i].rel);
        fprintf(o, "dir.%s.lib = /%s/lib64\n", kParts[i].name, kParts[i].rel);
    }
    for (size_t i = 0; i < sizeof kParts / sizeof kParts[0]; i++)
        if (kParts[i].present) emit_section(o, root, &kParts[i]);

    /* 默认 section（不在任何已知目录下的可执行文件） */
    fputs("\n[default]\n", o);
    if (is_dir(root, "system/lib64"))
        emit_ns(o, "default", "default", root, "system/lib64", "system/lib64/hw", NULL);

    int apex_n = 0;
    char adir[4096];
    snprintf(adir, sizeof adir, "%s/apex", root);
    DIR *d = opendir(adir);
    if (d) {
        struct dirent *e;
        while ((e = readdir(d))) {
            if (e->d_name[0] == '.') continue;
            char l64[512];
            snprintf(l64, sizeof l64, "apex/%s/lib64", e->d_name);
            if (!is_dir(root, l64)) continue;
            emit_apex_section(o, root, e->d_name);
            apex_n++;
        }
        closedir(d);
    }
    fclose(o);

    if (apex_info) write_apex_info(root, stdout);

    if (print) {
        FILE *f = fopen(target, "r");
        if (f) {
            char line[1024];
            while (fgets(line, sizeof line, f)) fputs(line, stdout);
            fclose(f);
        }
    }
    printf("ld.config.txt 已生成：%s（分区 %d 个，APEX 命名空间 %d 个）\n",
           target, (int)(kParts[0].present + kParts[1].present + kParts[2].present +
                         kParts[3].present + kParts[4].present), apex_n);
    return 0;
}