/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * zipinst —— Recovery ZIP / Magisk 模块安装器（客机内跑）
 *
 * 两件事：
 *   1. 读 ZIP（中央目录 + stored/deflate，deflate 用 zlib）
 *   2. 认三种包：
 *      · 带 META-INF/com/google/android/update-binary + updater-script 的 Recovery flashable zip
 *        → 用内置 edify 解释器解释 updater-script（只实现装文件相关的子集）
 *      · 带 module.prop 的 Magisk 模块 zip → 装到 <root>/data/adb/modules/<id>/
 *      · 其它 zip → 原样解开
 *
 * 用法
 *   zipinst list    <zip>
 *   zipinst extract <zip> <输出目录>
 *   zipinst install <zip> <box_root>
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <zlib.h>

typedef uint8_t u8; typedef uint16_t u16; typedef uint32_t u32; typedef uint64_t u64;

typedef struct {
    char name[512];
    u32 method;
    u32 comp_size;
    u32 uncomp_size;
    u32 local_off;
} zent_t;

static u8 *g_zip;
static size_t g_zip_len;
static zent_t *g_ent;
static int g_nent;

static u16 rd16(const u8 *p) { return (u16)(p[0] | (p[1] << 8)); }
static u32 rd32(const u8 *p) { return (u32)p[0] | ((u32)p[1] << 8) | ((u32)p[2] << 16) | ((u32)p[3] << 24); }

static int zip_load(const char *path)
{
    FILE *f = fopen(path, "rb");
    if (!f) { fprintf(stderr, "打不开 %s: %s\n", path, strerror(errno)); return -1; }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return -1; }
    g_zip = (u8 *)malloc((size_t)sz);
    if (!g_zip || fread(g_zip, 1, (size_t)sz, f) != (size_t)sz) { fclose(f); return -1; }
    fclose(f);
    g_zip_len = (size_t)sz;

    /* 找 EOCD（末尾 64KB 内） */
    size_t lim = g_zip_len > 65557 ? g_zip_len - 65557 : 0;
    long eocd = -1;
    for (size_t i = g_zip_len >= 22 ? g_zip_len - 22 : 0; ; i--) {
        if (rd32(g_zip + i) == 0x06054b50) { eocd = (long)i; break; }
        if (i == lim) break;
    }
    if (eocd < 0) { fprintf(stderr, "不是 zip（找不到 EOCD）\n"); return -1; }
    u16 total = rd16(g_zip + eocd + 10);
    u32 cd_off = rd32(g_zip + eocd + 16);
    if (cd_off >= g_zip_len) return -1;

    g_ent = (zent_t *)calloc(total ? total : 1, sizeof(zent_t));
    g_nent = 0;
    size_t p = cd_off;
    for (u16 i = 0; i < total; i++) {
        if (p + 46 > g_zip_len || rd32(g_zip + p) != 0x02014b50) break;
        u16 nlen = rd16(g_zip + p + 28);
        u16 elen = rd16(g_zip + p + 30);
        u16 clen = rd16(g_zip + p + 32);
        zent_t *e = &g_ent[g_nent];
        size_t cp = nlen < sizeof(e->name) - 1 ? nlen : sizeof(e->name) - 1;
        memcpy(e->name, g_zip + p + 46, cp);
        e->name[cp] = 0;
        e->method = rd16(g_zip + p + 10);
        e->comp_size = rd32(g_zip + p + 20);
        e->uncomp_size = rd32(g_zip + p + 24);
        e->local_off = rd32(g_zip + p + 42);
        g_nent++;
        p += 46 + nlen + elen + clen;
    }
    return g_nent;
}

/* 取出条目内容（malloc 返回，*out_len 给出长度） */
static u8 *zip_entry(const zent_t *e, size_t *out_len)
{
    if (e->local_off + 30 > g_zip_len) return NULL;
    u16 nlen = rd16(g_zip + e->local_off + 26);
    u16 elen = rd16(g_zip + e->local_off + 28);
    size_t data_off = (size_t)e->local_off + 30 + nlen + elen;
    if (data_off + e->comp_size > g_zip_len) return NULL;

    if (e->method == 0) {
        u8 *b = (u8 *)malloc(e->comp_size ? e->comp_size : 1);
        memcpy(b, g_zip + data_off, e->comp_size);
        if (out_len) *out_len = e->comp_size;
        return b;
    }
    if (e->method == 8) {
        u8 *b = (u8 *)malloc(e->uncomp_size ? e->uncomp_size : 1);
        z_stream s; memset(&s, 0, sizeof s);
        if (inflateInit2(&s, -MAX_WBITS) != Z_OK) { free(b); return NULL; }
        s.next_in = g_zip + data_off;
        s.avail_in = e->comp_size;
        s.next_out = b;
        s.avail_out = e->uncomp_size;
        int rc = inflate(&s, Z_FINISH);
        inflateEnd(&s);
        if (rc != Z_STREAM_END && rc != Z_OK) { free(b); return NULL; }
        if (out_len) *out_len = e->uncomp_size;
        return b;
    }
    fprintf(stderr, "不支持的压缩方式 %u（%s）\n", e->method, e->name);
    return NULL;
}

static int mkdir_p(const char *path)
{
    char tmp[4096];
    snprintf(tmp, sizeof tmp, "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        mkdir(tmp, 0755);
        *p = '/';
    }
    return mkdir(tmp, 0755) == 0 || errno == EEXIST ? 0 : -1;
}

static int write_file(const char *path, const void *data, size_t len, int mode)
{
    char dir[4096];
    snprintf(dir, sizeof dir, "%s", path);
    char *slash = strrchr(dir, '/');
    if (slash) { *slash = 0; mkdir_p(dir); }
    FILE *f = fopen(path, "wb");
    if (!f) return -1;
    if (len) fwrite(data, 1, len, f);
    fclose(f);
    chmod(path, (mode_t)mode);
    return 0;
}

static int extract_all(const char *outdir)
{
    int n = 0;
    for (int i = 0; i < g_nent; i++) {
        zent_t *e = &g_ent[i];
        size_t len = 0;
        u8 *b = zip_entry(e, &len);
        if (!b) continue;
        char path[8192];
        snprintf(path, sizeof path, "%s/%s", outdir, e->name);
        if (e->name[strlen(e->name) - 1] == '/') {
            mkdir_p(path);
        } else if (write_file(path, b, len, 0644) != 0) {
            fprintf(stderr, "写不了 %s\n", path);
        } else {
            n++;
        }
        free(b);
    }
    return n;
}

/* ---------------- edify 子集 ---------------- */

typedef struct {
    const char *base;     /* 解包出来的包目录 */
    const char *root;     /* 客机根 */
    int nfiles;
    int failed;
} edify_ctx;

static void ed_note(edify_ctx *c, const char *msg) { printf("[edify] %s\n", msg); }

/* 把包内相对路径映射到实际路径 */
static int pkg_extract_dir(edify_ctx *c, const char *src, const char *dst)
{
    char srcp[4096], dstp[4096];
    snprintf(srcp, sizeof srcp, "%s/%s", c->base, src);
    /* dst 是客机里的绝对路径，落到 root 下 */
    snprintf(dstp, sizeof dstp, "%s%s", c->root, dst);
    char cmd[8192];
    /* 用系统 cp -r 保持简单可靠；Android toybox 有 cp */
    snprintf(cmd, sizeof cmd, "cp -rf '%s'/. '%s'/ 2>/dev/null || mkdir -p '%s'", srcp, dstp, dstp);
    int rc = system(cmd);
    if (rc != 0) { c->failed = 1; return -1; }
    c->nfiles++;
    return 0;
}

static int pkg_extract_file(edify_ctx *c, const char *src, const char *dst)
{
    char srcp[4096], dstp[4096];
    snprintf(srcp, sizeof srcp, "%s/%s", c->base, src);
    snprintf(dstp, sizeof dstp, "%s%s", c->root, dst);
    FILE *in = fopen(srcp, "rb");
    if (!in) return -1;
    fseek(in, 0, SEEK_END); long sz = ftell(in); fseek(in, 0, SEEK_SET);
    u8 *b = (u8 *)malloc((size_t)(sz > 0 ? sz : 1));
    if (sz > 0) fread(b, 1, (size_t)sz, in);
    fclose(in);
    int rc = write_file(dstp, b, (size_t)(sz > 0 ? sz : 0), 0644);
    free(b);
    if (rc == 0) c->nfiles++;
    return rc;
}

/* 在 <root> 下生成相对符号链接：按路径段算公共前缀，宿主和客机解析都对 */
static void rel_symlink(const char *root, const char *target_abs, const char *link_abs)
{
    const char *t = target_abs, *l = link_abs;
    size_t rl = strlen(root);
    if (!strncmp(t, root, rl)) t += rl;
    if (!strncmp(l, root, rl)) l += rl;

    char tcopy[2048], lcopy[2048];
    snprintf(tcopy, sizeof tcopy, "%s", t);
    snprintf(lcopy, sizeof lcopy, "%s", l);

    /* 拆段 */
    char *tseg[64], *lseg[64];
    int tn = 0, ln = 0;
    for (char *q = strtok(tcopy, "/"); q && tn < 64; q = strtok(NULL, "/")) tseg[tn++] = q;
    for (char *q = strtok(lcopy, "/"); q && ln < 64; q = strtok(NULL, "/")) lseg[ln++] = q;

    /* link 的最后一段是文件名，不算目录层级 */
    int ldir = ln > 0 ? ln - 1 : 0;
    int common = 0;
    while (common < tn && common < ldir && !strcmp(tseg[common], lseg[common])) common++;

    char rel[4096] = {0};
    for (int i = common; i < ldir; i++) strncat(rel, "../", sizeof rel - strlen(rel) - 1);
    for (int i = common; i < tn; i++) {
        strncat(rel, tseg[i], sizeof rel - strlen(rel) - 1);
        if (i + 1 < tn) strncat(rel, "/", sizeof rel - strlen(rel) - 1);
    }
    if (!rel[0]) snprintf(rel, sizeof rel, "%s", tseg[tn - 1]);
    unlink(link_abs);
    if (symlink(rel, link_abs) != 0) fprintf(stderr, "symlink %s -> %s 失败: %s\n", link_abs, rel, strerror(errno));
}

/* 解析一行/一段 edify：func("a", "b"); 也支持无参 func(); */
static int run_edify_statement(edify_ctx *c, const char *s)
{
    const char *p = s;
    while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') p++;
    if (!*p || *p == '#') return 0;

    char fn[64] = {0};
    int fi = 0;
    while ((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') || *p == '_' || (*p >= '0' && *p <= '9')) {
        if (fi < 63) fn[fi++] = *p;
        p++;
    }
    if (!fi) return 0;
    while (*p == ' ' || *p == '\t') p++;
    if (*p != '(') return 0;
    p++;

    char args[4][4096]; int nargs = 0;
    while (*p && *p != ')' && nargs < 4) {
        while (*p == ' ' || *p == '\t' || *p == ',') p++;
        if (*p == '"') {
            p++;
            int k = 0;
            while (*p && *p != '"' && k < 4095) args[nargs][k++] = *p++;
            args[nargs][k] = 0;
            if (*p == '"') p++;
            nargs++;
        } else {
            /* 非字符串参数（数字 / 标识符），跳过 */
            int k = 0;
            while (*p && *p != ',' && *p != ')') {
                if (k < 4095 && *p != ' ') args[nargs][k++] = *p;
                p++;
            }
            args[nargs][k] = 0;
            nargs++;
        }
    }

    if (!strcmp(fn, "ui_print")) {
        if (nargs) ed_note(c, args[0]);
        return 0;
    }
    if (!strcmp(fn, "package_extract_dir")) {
        if (nargs >= 2) return pkg_extract_dir(c, args[0], args[1]);
        return 0;
    }
    if (!strcmp(fn, "package_extract_file")) {
        if (nargs >= 2) return pkg_extract_file(c, args[0], args[1]);
        return 0;
    }
    if (!strcmp(fn, "set_perm") || !strcmp(fn, "set_perm_recursive")) {
        /* set_perm(<path>, uid, gid, mode) */
        if (nargs >= 1) {
            char path[4096];
            snprintf(path, sizeof path, "%s%s", c->root, args[0]);
            if (!strcmp(fn, "set_perm_recursive")) {
                char cmd[8192];
                snprintf(cmd, sizeof cmd, "chmod -R 755 '%s' 2>/dev/null", path);
                system(cmd);
            } else if (nargs >= 4) {
                chmod(path, (mode_t)strtol(args[3], NULL, 8));
            }
        }
        return 0;
    }
    if (!strcmp(fn, "symlink")) {
        if (nargs >= 2) {
            char a[4096], b[4096];
            snprintf(a, sizeof a, "%s%s", c->root, args[0]);
            snprintf(b, sizeof b, "%s%s", c->root, args[1]);
            rel_symlink(c->root, a, b);
        }
        return 0;
    }
    if (!strcmp(fn, "mkdir")) {
        if (nargs >= 1) { char p[4096]; snprintf(p, sizeof p, "%s%s", c->root, args[0]); mkdir_p(p); }
        return 0;
    }
    if (!strcmp(fn, "delete")) {
        if (nargs >= 1) { char p[4096]; snprintf(p, sizeof p, "%s%s", c->root, args[0]); unlink(p); }
        return 0;
    }
    if (!strcmp(fn, "delete_recursive")) {
        if (nargs >= 1) {
            char p[4096]; snprintf(p, sizeof p, "%s%s", c->root, args[0]);
            char cmd[8192]; snprintf(cmd, sizeof cmd, "rm -rf '%s'", p); system(cmd);
        }
        return 0;
    }
    if (!strcmp(fn, "abort")) {
        c->failed = 1;
        ed_note(c, nargs ? args[0] : "安装脚本主动中止");
        return -1;
    }
    /* mount / unmount / show_progress / assert / run_program / format / write_raw_image：
       容器里不需要或不允许，记一行就跳过 */
    if (!strcmp(fn, "run_program") || !strcmp(fn, "format") || !strcmp(fn, "write_raw_image")) {
        ed_note(c, "跳过容器里不允许的指令");
        return 0;
    }
    return 0;
}

static int run_edify_script(edify_ctx *c, const char *path)
{
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    char *buf = NULL; size_t cap = 0;
    ssize_t n = getdelim(&buf, &cap, '\0', f);
    fclose(f);
    if (n < 0 || !buf) return -1;

    /* 顶层按 ';' 切开，跳过字符串内的分号 */
    char *p = buf;
    int inq = 0;
    char *start = buf;
    int stmts = 0;
    for (;;) {
        char ch = *p;
        if (ch == '"') inq = !inq;
        if ((ch == ';' && !inq) || ch == 0) {
            char save = *p;
            *p = 0;
            if (run_edify_statement(c, start) < 0) { *p = save; free(buf); return -1; }
            stmts++;
            *p = save;
            start = p + 1;
            if (ch == 0) break;
        }
        p++;
    }
    free(buf);
    printf("[edify] 执行 %d 条语句\n", stmts);
    return 0;
}

static zent_t *find_entry(const char *name)
{
    for (int i = 0; i < g_nent; i++)
        if (!strcmp(g_ent[i].name, name)) return &g_ent[i];
    return NULL;
}

static int install_recovery(edify_ctx *c, const char *tmpdir)
{
    zent_t *ub = find_entry("META-INF/com/google/android/update-binary");
    zent_t *us = find_entry("META-INF/com/google/android/updater-script");
    if (!ub || !us) {
        ed_note(c, "包里没有 update-binary / updater-script");
        return -1;
    }
    printf("[zipinst] 识别为 Recovery flashable zip（edify）\n");
    return run_edify_script(c, us->name[0] ? ({ static char p[8192]; snprintf(p, sizeof p, "%s/%s", tmpdir, us->name); p; }) : "");
}

static int install_magisk_module(const char *tmpdir, const char *root)
{
    char mp[8192];
    snprintf(mp, sizeof mp, "%s/module.prop", tmpdir);
    FILE *f = fopen(mp, "r");
    if (!f) return -1;
    char id[128] = {0}, name[256] = {0}, ver[64] = {0};
    char line[512];
    while (fgets(line, sizeof line, f)) {
        char *eq = strchr(line, '=');
        if (!eq) continue;
        *eq = 0;
        char *v = eq + 1;
        v[strcspn(v, "\r\n")] = 0;
        if (!strcmp(line, "id")) snprintf(id, sizeof id, "%s", v);
        else if (!strcmp(line, "name")) snprintf(name, sizeof name, "%s", v);
        else if (!strcmp(line, "version")) snprintf(ver, sizeof ver, "%s", v);
    }
    fclose(f);
    if (!id[0]) return -1;

    char dst[8192];
    snprintf(dst, sizeof dst, "%s/data/adb/modules/%s", root, id);
    char cmd[16384];
    snprintf(cmd, sizeof cmd, "rm -rf '%s' && mkdir -p '%s' && cp -rf '%s'/. '%s'/", dst, dst, tmpdir, dst);
    if (system(cmd) != 0) return -1;
    printf("[magisk] 模块已装入：%s（%s %s）\n", id, name, ver);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "用法: %s list <zip> | extract <zip> <目录> | install <zip> <box_root>\n", argv[0]);
        return 2;
    }
    if (zip_load(argv[2]) <= 0) return 1;

    if (!strcmp(argv[1], "list")) {
        for (int i = 0; i < g_nent; i++)
            printf("%10u  %s\n", g_ent[i].uncomp_size, g_ent[i].name);
        return 0;
    }
    if (!strcmp(argv[1], "extract")) {
        if (argc < 4) return 2;
        int n = extract_all(argv[3]);
        printf("解开 %d 个文件 -> %s\n", n, argv[3]);
        return 0;
    }
    if (!strcmp(argv[1], "install")) {
        if (argc < 4) return 2;
        const char *root = argv[3];
        char tmp[] = "/tmp/zipinst-XXXXXX";
        if (!mkdtemp(tmp)) { perror("mkdtemp"); return 1; }
        extract_all(tmp);
        edify_ctx c = { tmp, root, 0, 0 };

        int rc;
        if (find_entry("META-INF/com/google/android/updater-script")) {
            rc = install_recovery(&c, tmp);
        } else if (find_entry("module.prop")) {
            rc = install_magisk_module(tmp, root);
        } else {
            printf("[zipinst] 普通 zip，直接解到 <%s>/data/local/tmp/zipinst\n", root);
            char dst[8192];
            snprintf(dst, sizeof dst, "%s/data/local/tmp/zipinst", root);
            char cmd[16384];
            snprintf(cmd, sizeof cmd, "mkdir -p '%s' && cp -rf '%s'/. '%s'/", dst, tmp, dst);
            rc = system(cmd) == 0 ? 0 : 1;
        }
        char rm[8192];
        snprintf(rm, sizeof rm, "rm -rf '%s'", tmp);
        system(rm);
        printf("安装%s（装文件 %d 个）\n", rc == 0 ? "完成" : "失败", c.nfiles);
        return rc == 0 ? 0 : 1;
    }
    fprintf(stderr, "未知子命令 %s\n", argv[1]);
    return 2;
}