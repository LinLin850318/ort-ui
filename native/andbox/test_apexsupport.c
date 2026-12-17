/* SPDX-License-Identifier: GPL-3.0-or-later */
/* libapexsupport 自检：内联清单解析（packageName/versionName/isActive）+ 落盘文件 load/list/is_active */
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
typedef struct apex_entry { char name[128]; char version[64]; int active; } apex_entry_t;
int apex_support_parse(const char *xml, apex_entry_t *out, int cap);
int apex_support_load(const char *xml_path, apex_entry_t *out, int cap);
int apex_support_is_active(const char *xml_path, const char *pkg);
int apex_support_list(const char *xml_path, char *buf, size_t cap);

static const char *XML =
"<?xml version=\"1.0\"?>\n"
"<apex-info-list>\n"
"  <apex-info imagePath=\"/system/apex/com.android.art.apex\" packageName=\"com.android.art\" versionName=\"350000000\" isActive=\"true\" />\n"
"  <apex-info imagePath=\"/system/apex/com.android.runtime.apex\" packageName=\"com.android.runtime\" versionName=\"350000000\" isActive=\"true\" />\n"
"  <apex-info imagePath=\"/data/apex/active/com.example.app.apex\" packageName=\"com.example.app\" versionName=\"1.2\" isActive=\"false\" />\n"
"</apex-info-list>\n";

int main(void)
{
    int ok = 1;
    apex_entry_t es[8];
    int n = apex_support_parse(XML, es, 8);
    printf("[apex] parse n=%d\n", n);
    for (int i = 0; i < n; i++) printf("[apex]   %s %s active=%d\n", es[i].name, es[i].version, es[i].active);
    if (n != 3) ok = 0;
    if (n == 3) {
        if (strcmp(es[0].name, "com.android.art") || !es[0].active) ok = 0;
        if (strcmp(es[2].name, "com.example.app") || es[2].active || strcmp(es[2].version, "1.2")) ok = 0;
    }
    const char *path = "/tmp/apex-info-selftest.xml";
    FILE *f = fopen(path, "wb");
    if (f) { fwrite(XML, 1, strlen(XML), f); fclose(f); }
    n = apex_support_load(path, es, 8);
    char list[512];
    apex_support_list(path, list, sizeof list);
    printf("[apex] load n=%d isActive(art)=%d isActive(app)=%d isActive(nope)=%d\n",
           n, apex_support_is_active(path, "com.android.art"),
           apex_support_is_active(path, "com.example.app"),
           apex_support_is_active(path, "com.nope"));
    printf("[apex] list:\n%s", list);
    if (n != 3 || !apex_support_is_active(path, "com.android.art") ||
        apex_support_is_active(path, "com.example.app") ||
        apex_support_is_active(path, "com.nope")) ok = 0;
    if (!strstr(list, "com.android.art 350000000 active") || !strstr(list, "com.example.app 1.2 inactive")) ok = 0;
    remove(path);
    printf("[apex] %s\n", ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
