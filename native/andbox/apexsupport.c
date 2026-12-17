/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * apexsupport.c —— 客机侧 APEX 元数据支撑库 libapexsupport.so（对标 AndVM 的
 * a16_libapexsupport，vc131）
 *
 * 说明（不冒充 AOSP 内部符号）：本层提供的是容器里读取 APEX 清单的公开约定，
 * 解析 <root>/apex/apex-info-list.xml（或任意给定 xml）里的 <apex> 节点，
 * 导出：
 *   int apex_support_parse(const char *xml, apex_entry_t *out, int cap);
 *   int apex_support_load(const char *xml_path, apex_entry_t *out, int cap);
 *   int apex_support_is_active(const char *xml_path, const char *pkg);
 *   int apex_support_list(const char *xml_path, char *buf, size_t cap);（每行 "name version active"）
 *
 * 与 ldcfg --apex-info 生成器配套：ldcfg 写清单，本库读清单。
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>

typedef struct apex_entry {
    char name[128];
    char version[64];
    int active; /* 1=isActive="true" */
} apex_entry_t;

/* 在 tag 文本 [p,end) 中找 key="value"，拷到 dst（去尾引号） */
static int attr(const char *p, const char *end, const char *key, char *dst, size_t cap)
{
    char pat[64];
    snprintf(pat, sizeof pat, "%s=\"", key);
    size_t pl = strlen(pat);
    for (const char *q = p; q + pl < end; q++) {
        if (memcmp(q, pat, pl) == 0) {
            const char *v = q + pl;
            const char *e = v;
            while (e < end && *e != '"') e++;
            size_t n = (size_t)(e - v);
            if (n >= cap) n = cap - 1;
            memcpy(dst, v, n);
            dst[n] = 0;
            return 1;
        }
    }
    return 0;
}

int apex_support_parse(const char *xml, apex_entry_t *out, int cap)
{
    if (!xml || !out || cap <= 0) return -1;
    int n = 0;
    const char *p = xml;
    while (n < cap) {
        const char *t = strstr(p, "<apex");
        if (!t) break;
        /* 接受 <apex ...> 与 AOSP 清单里的 <apex-info ...>，避开 <apex-info-list>（后跟 '>'） */
        char nx = t[5];
        if (nx == '>') { p = t + 5; continue; }
        if (nx != ' ' && nx != '\t' && nx != '\n' && nx != '\r' && nx != '-') { p = t + 5; continue; }
        const char *e = strchr(t, '>');
        if (!e) break;
        apex_entry_t *a = &out[n];
        memset(a, 0, sizeof *a);
        char act[16] = "true";
        if (!attr(t, e, "packageName", a->name, sizeof a->name)) { p = e + 1; continue; }
        attr(t, e, "versionName", a->version, sizeof a->version);
        attr(t, e, "isActive", act, sizeof act);
        a->active = strcmp(act, "true") == 0 || strcmp(act, "1") == 0;
        n++;
        p = e + 1;
    }
    return n;
}

int apex_support_load(const char *xml_path, apex_entry_t *out, int cap)
{
    if (!xml_path) return -1;
    FILE *f = fopen(xml_path, "rb");
    if (!f) return -1;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz < 0 || sz > (16 << 20)) { fclose(f); return -1; }
    char *buf = malloc((size_t)sz + 1);
    if (!buf) { fclose(f); return -1; }
    size_t rd = fread(buf, 1, (size_t)sz, f);
    buf[rd] = 0;
    fclose(f);
    int n = apex_support_parse(buf, out, cap);
    free(buf);
    return n;
}

int apex_support_is_active(const char *xml_path, const char *pkg)
{
    apex_entry_t es[64];
    int n = apex_support_load(xml_path, es, 64);
    if (n <= 0 || !pkg) return 0;
    for (int i = 0; i < n; i++)
        if (strcmp(es[i].name, pkg) == 0) return es[i].active;
    return 0;
}

int apex_support_list(const char *xml_path, char *buf, size_t cap)
{
    apex_entry_t es[64];
    int n = apex_support_load(xml_path, es, 64);
    if (n < 0 || !buf || cap == 0) return -1;
    size_t used = 0;
    buf[0] = 0;
    for (int i = 0; i < n; i++) {
        int w = snprintf(buf + used, cap - used, "%s %s %s\n", es[i].name,
                         es[i].version[0] ? es[i].version : "-", es[i].active ? "active" : "inactive");
        if (w < 0 || (size_t)w >= cap - used) break;
        used += (size_t)w;
    }
    return n;
}
