/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * lspdctl —— 客机内的 LSPosed 兼容层（模块管理与加载清单）
 *
 * 真 LSPosed 靠 zygote 注入（Riru/Zygisk）在 app_process 里跑 xposed 桥。
 * 容器路线里我们不做 zygote 注入，而是：
 *   · 按 LSPosed 的目录/文件约定识别模块（META-INF/xposed/*）
 *   · 生成一份"加载清单"给 andbox-init / app_process 包装器读
 *   · 需要进程内 hook 时用内联 hook 引擎（xphook）顶上，
 *     这条路不依赖 ART 内部结构，代价是只能 hook native 函数
 *
 * 约定：
 *   <root>/data/adb/modules/<id>/META-INF/xposed/module.prop   （id/name/versionCode/…）
 *   <root>/data/adb/modules/<id>/META-INF/xposed/scope.list    （要作用的包名）
 *   <root>/data/adb/modules/<id>/META-INF/xposed/java_init.list（入口类）
 *   <root>/data/adb/lspd/disabled/<id>                         存在 = 禁用
 *   <root>/data/adb/lspd/loaded.txt                            加载清单
 *
 * 用法
 *   lspdctl init    <root>
 *   lspdctl list    <root>
 *   lspdctl enable  <root> <id>
 *   lspdctl disable <root> <id>
 *   lspdctl scope   <root> <id>
 *   lspdctl load    <root>
 *   lspdctl hooktest
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <dirent.h>
#include <errno.h>
#include <sys/stat.h>
#include "xphook.h"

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

static int get_prop(const char *file, const char *key, char *out, size_t n)
{
    FILE *f = fopen(file, "r");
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

static int is_xposed_module(const char *moddir)
{
    char p[2000];
    snprintf(p, sizeof(p), "%s/META-INF/xposed/module.prop", moddir);
    if (exists(p)) return 1;
    snprintf(p, sizeof(p), "%s/META-INF/xposed", moddir);
    return exists(p);
}

static int scan(const char *root, char ids[][256], int max)
{
    char dir[1200];
    snprintf(dir, sizeof(dir), "%s/data/adb/modules", root);
    DIR *d = opendir(dir);
    if (!d) return 0;
    int n = 0;
    struct dirent *e;
    while ((e = readdir(d)) && n < max) {
        if (e->d_name[0] == '.') continue;
        char m[2000];
        snprintf(m, sizeof(m), "%s/%s", dir, e->d_name);
        struct stat st;
        if (stat(m, &st) || !S_ISDIR(st.st_mode)) continue;
        if (!is_xposed_module(m)) continue;
        snprintf(ids[n], 256, "%s", e->d_name);
        n++;
    }
    closedir(d);
    return n;
}

static int disabled(const char *root, const char *id)
{
    char p[400];
    snprintf(p, sizeof(p), "%s/data/adb/lspd/disabled/%s", root, id);
    return exists(p);
}

static int cmd_init(const char *root)
{
    char p[600];
    snprintf(p, sizeof(p), "%s/data/adb/lspd", root);           mkdir_p(p);
    snprintf(p, sizeof(p), "%s/data/adb/lspd/disabled", root);  mkdir_p(p);
    snprintf(p, sizeof(p), "%s/data/adb/lspd/log", root);       mkdir_p(p);
    snprintf(p, sizeof(p), "%s/data/adb/lspd/config", root);
    if (!exists(p)) {
        FILE *f = fopen(p, "w");
        if (f) { fprintf(f, "log_level=info\nnative_hook=1\nzygote_inject=0\n"); fclose(f); }
    }
    printf("lspd init ok: %s\n", root);
    return 0;
}

static int cmd_list(const char *root)
{
    static char ids[64][256];
    int n = scan(root, ids, 64);
    printf("xposed modules: %d\n", n);
    for (int i = 0; i < n; i++) {
        char d[1200], prop[1400];
        snprintf(d, sizeof(d), "%s/data/adb/modules/%s", root, ids[i]);
        char name[256] = "", ver[64] = "", scope_cnt[16] = "";
        snprintf(prop, sizeof(prop), "%s/META-INF/xposed/module.prop", d);
        get_prop(prop, "name", name, sizeof(name));
        get_prop(prop, "version", ver, sizeof(ver));
        snprintf(prop, sizeof(prop), "%s/META-INF/xposed/scope.list", d);
        if (exists(prop)) {
            FILE *f = fopen(prop, "r");
            int c = 0;
            if (f) { char l[256]; while (fgets(l, sizeof(l), f)) if (l[0] != '\n') c++; fclose(f); }
            snprintf(scope_cnt, sizeof(scope_cnt), "%d", c);
        } else snprintf(scope_cnt, sizeof(scope_cnt), "-");
        printf("%-24s %-8s %-24s %-10s scope=%s\n", ids[i],
               disabled(root, ids[i]) ? "disabled" : "enabled",
               name[0] ? name : "(no name)", ver, scope_cnt);
    }
    return 0;
}

static int cmd_toggle(const char *root, const char *id, int on)
{
    char p[600];
    snprintf(p, sizeof(p), "%s/data/adb/lspd/disabled/%s", root, id);
    if (on) {
        char dir[600];
        snprintf(dir, sizeof(dir), "%s/data/adb/lspd/disabled", root);
        mkdir_p(dir);
        FILE *f = fopen(p, "w");
        if (!f) { fprintf(stderr, "无法禁用 %s: %s\n", id, strerror(errno)); return 1; }
        fclose(f);
        printf("lspd: %s 已禁用\n", id);
        return 0;
    }
    if (unlink(p) != 0 && errno != ENOENT) { fprintf(stderr, "%s\n", strerror(errno)); return 1; }
    printf("lspd: %s 已启用\n", id);
    return 0;
}

static int cmd_scope(const char *root, const char *id)
{
    char p[1400];
    snprintf(p, sizeof(p), "%s/data/adb/modules/%s/META-INF/xposed/scope.list", root, id);
    FILE *f = fopen(p, "r");
    if (!f) { printf("%s: 无 scope.list\n", id); return 0; }
    char line[512];
    while (fgets(line, sizeof(line), f)) {
        char *nl = strchr(line, '\n');
        if (nl) *nl = 0;
        if (line[0]) printf("%s -> %s\n", id, line);
    }
    fclose(f);
    return 0;
}

/* 生成加载清单：每个启用的模块一行 "<id>|<入口类逗号列表>|<包名列表>" */
static int cmd_load(const char *root)
{
    static char ids[64][256];
    int n = scan(root, ids, 64);
    char out[600];
    snprintf(out, sizeof(out), "%s/data/adb/lspd/loaded.txt", root);
    FILE *o = fopen(out, "w");
    if (!o) { fprintf(stderr, "写 %s 失败: %s\n", out, strerror(errno)); return 1; }
    int cnt = 0;
    for (int i = 0; i < n; i++) {
        if (disabled(root, ids[i])) continue;
        char base[1200], f[1400], buf[1024] = "";
        snprintf(base, sizeof(base), "%s/data/adb/modules/%s/META-INF/xposed", root, ids[i]);
        snprintf(f, sizeof(f), "%s/java_init.list", base);
        FILE *j = fopen(f, "r");
        if (j) {
            char line[256];
            while (fgets(line, sizeof(line), j)) {
                char *nl = strchr(line, '\n');
                if (nl) *nl = 0;
                if (!line[0]) continue;
                if (buf[0]) strncat(buf, ",", sizeof(buf) - strlen(buf) - 1);
                strncat(buf, line, sizeof(buf) - strlen(buf) - 1);
            }
            fclose(j);
        }
        snprintf(f, sizeof(f), "%s/scope.list", base);
        char scopes[1024] = "";
        FILE *s = fopen(f, "r");
        if (s) {
            char line[256];
            while (fgets(line, sizeof(line), s)) {
                char *nl = strchr(line, '\n');
                if (nl) *nl = 0;
                if (!line[0]) continue;
                if (scopes[0]) strncat(scopes, ",", sizeof(scopes) - strlen(scopes) - 1);
                strncat(scopes, line, sizeof(scopes) - strlen(scopes) - 1);
            }
            fclose(s);
        }
        fprintf(o, "%s|%s|%s\n", ids[i], buf[0] ? buf : "-", scopes[0] ? scopes : "*");
        cnt++;
    }
    fclose(o);
    printf("load: %d 个模块写入 %s\n", cnt, out);
    return 0;
}

/* hooktest：验证内联 hook 引擎在客机上能用（xposed 的 native 通道） */
static int g_scale = 3;
__attribute__((noinline)) static int guest_target(int a, int b)
{
    int r = a + b + g_scale;
    asm volatile("" : "+r"(r));
    return r * 2;
}
static int (*orig_target)(int, int);
static int guest_detour(int a, int b) { return 10000 + a * 100 + b; }

static int cmd_hooktest(void)
{
    printf("hooktest: before=%d\n", guest_target(1, 2));
    orig_target = (int (*)(int, int))xp_hook((void *)guest_target, (void *)guest_detour);
    if (!orig_target) { printf("hooktest: FAIL（hook 装不上）\n"); return 1; }
    int hooked = guest_target(1, 2);
    unsigned char *cp = (unsigned char *)orig_target;
    printf("hooktest: tramp=%p bytes:", (void *)cp);
    for (int i = 0; i < 16; i++) printf(" %02x", cp[i]);
    printf("\n");
    int via = orig_target(1, 2);
    int ok1 = (hooked == 10102);
    int ok2 = (via == 12);        /* (1+2+3)*2 */
    printf("hooktest: hooked=%d (期望 10102) orig=%d (期望 12)\n", hooked, via);
    xp_unhook((void *)guest_target);
    int back = guest_target(1, 2);
    printf("hooktest: unhook=%d (期望 12)  active=%d\n", back, xp_active((void *)guest_target));
    int pass = ok1 && ok2 && back == 12;
    printf("hooktest: %s\n", pass ? "PASS" : "FAIL");
    return pass ? 0 : 1;
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr,
                "用法:\n"
                "  lspdctl init    <root>\n"
                "  lspdctl list    <root>\n"
                "  lspdctl enable  <root> <id>\n"
                "  lspdctl disable <root> <id>\n"
                "  lspdctl scope   <root> <id>\n"
                "  lspdctl load    <root>\n"
                "  lspdctl hooktest\n");
        return 2;
    }
    if (!strcmp(argv[1], "hooktest")) return cmd_hooktest();
    if (argc < 3) { fprintf(stderr, "%s 需要 <root>\n", argv[1]); return 2; }
    const char *cmd = argv[1], *root = argv[2];
    if (!strcmp(cmd, "init")) return cmd_init(root);
    if (!strcmp(cmd, "list")) return cmd_list(root);
    if (!strcmp(cmd, "load")) return cmd_load(root);
    if (!strcmp(cmd, "enable") || !strcmp(cmd, "disable")) {
        if (argc < 4) { fprintf(stderr, "%s 需要 <id>\n", cmd); return 2; }
        return cmd_toggle(root, argv[3], !strcmp(cmd, "disable"));
    }
    if (!strcmp(cmd, "scope")) {
        if (argc < 4) { fprintf(stderr, "scope 需要 <id>\n"); return 2; }
        return cmd_scope(root, argv[3]);
    }
    fprintf(stderr, "未知子命令: %s\n", cmd);
    return 2;
}
