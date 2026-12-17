/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * selabel —— 用户态 SELinux 上下文查询（对标 AndVM 的 selinux_*_policy 层）。
 *
 * 宿主内核的策略不可改；客机里的 libselinux 查 /system/etc/selinux/ 下的
 * *_file_contexts / *_property_contexts / *_service_contexts 时，需要有人按
 * AOSP 的规则给出一致的答案。本工具把盒子里的文本策略读进来，自己实现
 * selabel 的匹配规则：
 *   - file_contexts：正则整串匹配，命中的规则里取「字面前缀最长」的一条，
 *     同长取文件中靠后的那条（与 libselinux 的 stem 优先一致）；
 *   - property_contexts：prefix / exact 两种；exact 相同长度时优先；
 *   - service_contexts：精确匹配。
 *
 * 用法：
 *   selabel <盒子根> --path /system/bin/init --prop ro.build.version.sdk \
 *           --service SurfaceFlinger
 *   selabel <盒子根> --check-rc /system/etc/init/hw/init.rc
 *   selabel <盒子根> --stats
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>
#include <regex.h>
#include <sys/stat.h>
#include <errno.h>

#define MAX_RULES 20000
#define MAX_FILES 12
#define CTX_LEN 160
#define RE_LEN 1024

struct file_rule {
    char re[RE_LEN];
    char ctx[CTX_LEN];
    char src[256];
    int order;
    int stem;        /* 字面前缀长度 */
    int meta;        /* 含正则元字符 */
    regex_t *preg;
};

struct str_rule {
    char key[256];
    char ctx[CTX_LEN];
    int exact;
    int order;
};

static struct file_rule g_file[MAX_RULES];
static int g_nfile;
static struct str_rule g_prop[MAX_RULES];
static int g_nprop;
static struct str_rule g_svc[MAX_RULES];
static int g_nsvc;
static int g_kind; /* 0=file 1=prop 2=svc */

static char *trim(char *s)
{
    while (*s && isspace((unsigned char)*s)) s++;
    char *e = s + strlen(s);
    while (e > s && isspace((unsigned char)e[-1])) *--e = 0;
    return s;
}

static int has_meta(const char *s)
{
    return strpbrk(s, ".^$*+?()[]{}|\\") != NULL;
}

/* 仅把字面量前缀（第一个元字符之前）算作 stem，和 libselinux 的启发式一致。 */
static int stem_len(const char *re)
{
    int n = 0;
    int i = 0;
    while (re[i]) {
        char c = re[i];
        if (c == '\\' && re[i + 1]) { n++; i += 2; continue; }
        if (strchr(".^$*+?()[]{}|", c)) break;
        n++;
        i++;
    }
    return n;
}

static int load_str_table(const char *root, const char *const *subs, int kind,
                          struct str_rule *tab, int *ntab)
{
    for (int k = 0; subs[k]; k++) {
        char path[4096];
        snprintf(path, sizeof path, "%s/%s", root, subs[k]);
        FILE *f = fopen(path, "r");
        if (!f) continue;
        char line[2048];
        while (fgets(line, sizeof line, f)) {
            char *p = trim(line);
            if (!*p || *p == '#') continue;
            char *t1 = strchr(p, '\t');
            char *t2 = strchr(p, ' ');
            char *sep = t1 ? t1 : t2;
            if (!sep) continue;
            *sep = 0;
            char *key = p;
            char *rest = trim(sep + 1);
            char *ctx = rest;
            char *sp = rest;
            while (*sp && !isspace((unsigned char)*sp)) sp++;
            if (*sp) { *sp = 0; char *type = trim(sp + 1); (void)type; }
            if (!*ctx) continue;
            if (*ntab >= MAX_RULES) { fclose(f); return 0; }
            struct str_rule *r = &tab[*ntab];
            memset(r, 0, sizeof *r);
            snprintf(r->key, sizeof r->key, "%s", key);
            snprintf(r->ctx, sizeof r->ctx, "%s", ctx);
            r->order = *ntab;
            /* property_contexts 第三列：exact / prefix；缺省 prefix */
            if (kind == 1 && sp != rest) {
                char *tp = sp + 1;
                while (*tp && isspace((unsigned char)*tp)) tp++;
                r->exact = (strncmp(tp, "exact", 5) == 0);
            }
            (*ntab)++;
        }
        fclose(f);
    }
    return 0;
}

static int load_file_contexts(const char *root)
{
    const char *subs[] = {
        "system/etc/selinux/plat_file_contexts",
        "system_ext/etc/selinux/system_ext_file_contexts",
        "product/etc/selinux/product_file_contexts",
        "vendor/etc/selinux/vendor_file_contexts",
        "odm/etc/selinux/odm_file_contexts",
        NULL
    };
    for (int k = 0; subs[k]; k++) {
        char path[4096];
        snprintf(path, sizeof path, "%s/%s", root, subs[k]);
        FILE *f = fopen(path, "r");
        if (!f) continue;
        char line[4096];
        while (fgets(line, sizeof line, f)) {
            char *p = trim(line);
            if (!*p || *p == '#') continue;
            char *t = p;
            while (*t && *t != '\t' && *t != ' ') t++;
            if (!*t) continue;
            char sep = *t;
            *t = 0;
            char *re = p;
            char *ctx = trim(t + 1);
            if (sep && !*ctx) continue;
            if (strlen(re) >= RE_LEN || strlen(ctx) >= CTX_LEN) continue;
            if (strstr(re, "--") && re[0] == '-') continue; /* 标志行，不支持 */
            if (g_nfile >= MAX_RULES) break;
            struct file_rule *r = &g_file[g_nfile];
            memset(r, 0, sizeof *r);
            snprintf(r->re, sizeof r->re, "%s", re);
            snprintf(r->ctx, sizeof r->ctx, "%s", ctx);
            snprintf(r->src, sizeof r->src, "%s", subs[k]);
            r->order = g_nfile;
            r->stem = stem_len(re);
            r->meta = has_meta(re);
            r->preg = calloc(1, sizeof *r->preg);
            int flags = REG_EXTENDED | REG_NOSUB;
            if (regcomp(r->preg, r->re, flags) != 0) {
                free(r->preg);
                r->preg = NULL;
            }
            g_nfile++;
        }
        fclose(f);
    }
    return 0;
}

/* 文件路径查询：字面前缀最长者胜，同长取靠后。 */
static struct file_rule *lookup_path(const char *path)
{
    struct file_rule *best = NULL;
    for (int i = 0; i < g_nfile; i++) {
        struct file_rule *r = &g_file[i];
        if (!r->preg) continue;
        if (regexec(r->preg, path, 0, NULL, 0) != 0) continue;
        if (!best || r->stem > best->stem ||
            (r->stem == best->stem && r->order > best->order)) best = r;
    }
    return best;
}

static struct str_rule *lookup_prop(const char *name)
{
    struct str_rule *best = NULL;
    size_t best_len = 0;
    for (int i = 0; i < g_nprop; i++) {
        struct str_rule *r = &g_prop[i];
        size_t kl = strlen(r->key);
        int hit = r->exact ? (strcmp(r->key, name) == 0)
                           : (strncmp(name, r->key, kl) == 0);
        if (!hit) continue;
        if (!best || kl > best_len) { best = r; best_len = kl; continue; }
        if (kl == best_len) {
            if (r->exact && !best->exact) best = r;
            else if (r->exact == best->exact && r->order > best->order) best = r;
        }
    }
    return best;
}

static struct str_rule *lookup_svc(const char *name)
{
    for (int i = g_nsvc - 1; i >= 0; i--) {
        if (strcmp(g_svc[i].key, name) == 0) return &g_svc[i];
    }
    return NULL;
}

static int cmd_stats(const char *root)
{
    int exact = 0;
    for (int i = 0; i < g_nprop; i++) exact += g_prop[i].exact;
    int compiled = 0;
    for (int i = 0; i < g_nfile; i++) compiled += g_file[i].preg != NULL;
    printf("盒子 %s\n", root);
    printf("file_contexts 规则 %d 条（正则可用 %d 条）\n", g_nfile, compiled);
    printf("property_contexts 规则 %d 条（exact %d / prefix %d）\n",
           g_nprop, exact, g_nprop - exact);
    printf("service_contexts 规则 %d 条\n", g_nsvc);
    if (!g_nfile && !g_nprop && !g_nsvc)
        printf("（盒子里没有文本策略：真实 GSI 的 plat_file_contexts 为二进制格式时本工具不解析）\n");
    return 0;
}

/* init.rc 里带 seclabel 的服务：可执行文件在 file_contexts 里的 exec 上下文
 * 应与域一致（域 u:r:D:s0 → 期望 u:object_r:D_exec:s0）。 */
struct rc_svc { char svc[128], exe[512], seclabel[128]; };

static void rc_eval(struct rc_svc *s, int *total, int *ok, int *miss, int *bad)
{
    if (!s->svc[0]) return;
    (*total)++;
    char execctx[CTX_LEN + 32];
    const char *dom = s->seclabel;
    if (strncmp(dom, "u:r:", 4) == 0) dom += 4;
    char base[128];
    snprintf(base, sizeof base, "%s", dom);
    char *c = strchr(base, ':');
    if (c) *c = 0;
    snprintf(execctx, sizeof execctx, "u:object_r:%s_exec:s0", base);
    struct file_rule *r = s->seclabel[0] && s->exe[0] ? lookup_path(s->exe) : NULL;
    if (!r) { (*miss)++; }
    else if (strcmp(r->ctx, execctx) == 0) { (*ok)++; }
    else {
        (*bad)++;
        printf("不一致 %-28s %s\n   期望 %s\n   实际 %s（%s）\n",
               s->svc, s->exe, execctx, r->ctx, r->src);
    }
    s->svc[0] = s->exe[0] = s->seclabel[0] = 0;
}

static int cmd_check_rc(const char *root, const char *rel)
{
    char path[4096];
    snprintf(path, sizeof path, "%s/%s", root, rel);
    FILE *f = fopen(path, "r");
    if (!f) { fprintf(stderr, "打不开 %s: %s\n", path, strerror(errno)); return 2; }
    char line[2048];
    struct rc_svc cur;
    memset(&cur, 0, sizeof cur);
    int total = 0, ok = 0, miss = 0, bad = 0;
    while (fgets(line, sizeof line, f)) {
        char *p = trim(line);
        if (!*p || *p == '#') continue;
        if (strncmp(p, "service ", 8) == 0) {
            rc_eval(&cur, &total, &ok, &miss, &bad);
            char name[128] = "", exe[512] = "";
            int n = sscanf(p + 8, "%127s %511s", name, exe);
            if (n >= 1) snprintf(cur.svc, sizeof cur.svc, "%s", name);
            if (n >= 2 && exe[0] == '/') snprintf(cur.exe, sizeof cur.exe, "%s", exe);
            continue;
        }
        if (strncmp(p, "seclabel ", 9) == 0) {
            char v[128] = "";
            if (sscanf(p + 9, "%127s", v) == 1) snprintf(cur.seclabel, sizeof cur.seclabel, "%s", v);
            continue;
        }
        if (cur.svc[0] && !cur.exe[0] && p[0] == '/') {
            char v[512] = "";
            if (sscanf(p, "%511s", v) == 1) snprintf(cur.exe, sizeof cur.exe, "%s", v);
            continue;
        }
        if (strncmp(p, "on ", 3) == 0)
            rc_eval(&cur, &total, &ok, &miss, &bad);
    }
    rc_eval(&cur, &total, &ok, &miss, &bad);
    fclose(f);
    printf("init 服务 %d 个：seclabel 一致 %d，不一致 %d，缺策略/缺 seclabel %d\n",
           total, ok, bad, miss);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: %s <盒子根> [--path P]... [--prop K]... "
                        "[--service S]... [--check-rc file] [--stats]\n", argv[0]);
        return 2;
    }
    const char *root = argv[1];
    load_file_contexts(root);
    const char *psubs[] = {
        "system/etc/selinux/plat_property_contexts",
        "system_ext/etc/selinux/system_ext_property_contexts",
        "product/etc/selinux/product_property_contexts",
        "vendor/etc/selinux/vendor_property_contexts",
        "odm/etc/selinux/odm_property_contexts", NULL };
    const char *ssubs[] = {
        "system/etc/selinux/plat_service_contexts",
        "system_ext/etc/selinux/system_ext_service_contexts",
        "product/etc/selinux/product_service_contexts",
        "vendor/etc/selinux/vendor_service_contexts",
        "odm/etc/selinux/odm_service_contexts", NULL };
    load_str_table(root, psubs, 1, g_prop, &g_nprop);
    load_str_table(root, ssubs, 2, g_svc, &g_nsvc);

    int show_stats = 0, check_rc = 0, rc_fail = 0;
    for (int i = 2; i < argc; i++) {
        if (strcmp(argv[i], "--path") == 0 && i + 1 < argc) {
            const char *p = argv[++i];
            struct file_rule *r = lookup_path(p);
            if (r) printf("%s -> %s  [%s]\n", p, r->ctx, r->src);
            else printf("%s -> 未命中\n", p);
        } else if (strcmp(argv[i], "--prop") == 0 && i + 1 < argc) {
            const char *p = argv[++i];
            struct str_rule *r = lookup_prop(p);
            if (r) printf("prop %s -> %s (%s)\n", p, r->ctx, r->exact ? "exact" : "prefix");
            else printf("prop %s -> 未命中\n", p);
        } else if (strcmp(argv[i], "--service") == 0 && i + 1 < argc) {
            const char *p = argv[++i];
            struct str_rule *r = lookup_svc(p);
            if (r) printf("service %s -> %s\n", p, r->ctx);
            else printf("service %s -> 未命中\n", p);
        } else if (strcmp(argv[i], "--check-rc") == 0 && i + 1 < argc) {
            check_rc = 1;
            if (cmd_check_rc(root, argv[++i]) != 0) rc_fail = 1;
        } else if (strcmp(argv[i], "--stats") == 0) {
            show_stats = 1;
        }
    }
    if (show_stats) cmd_stats(root);
    (void)check_rc;
    return rc_fail;
}