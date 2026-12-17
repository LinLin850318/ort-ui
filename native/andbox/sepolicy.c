/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * sepolicy —— 盒子里给 guest 的 SELinux 上下文表。
 *
 * guest 的 libselinux 会读 /system/etc/selinux/{plat_file_contexts,
 * plat_property_contexts, config}。真实策略由宿主内核强制，应用改不了；
 * 这里生成与 AOSP 默认一致的映射，让 guest 侧的查询（matchpathcon 等）
 * 能得到合理答案，而不是因为文件缺失直接失败。
 */
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <errno.h>

static int put(const char *dir, const char *name, const char *body)
{
    char path[4096];
    snprintf(path, sizeof path, "%s/%s", dir, name);
    FILE *f = fopen(path, "w");
    if (!f) { perror(path); return -1; }
    fputs(body, f);
    fclose(f);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 2) { fprintf(stderr, "用法: %s <盒子根>\n", argv[0]); return 2; }
    char dir[4096], sub[4096];
    char base[4096];
    snprintf(base, sizeof base, "%s/system", argv[1]);
    mkdir(base, 0755);
    snprintf(sub, sizeof sub, "%s/system/etc", argv[1]);
    mkdir(sub, 0755);
    snprintf(dir, sizeof dir, "%s/system/etc/selinux", argv[1]);
    if (mkdir(dir, 0755) != 0 && errno != EEXIST) { perror("mkdir selinux"); return 1; }

    put(dir, "plat_file_contexts",
        "/system/bin(/.*)?\tu:object_r:system_file:s0\n"
        "/system/lib64(/.*)?\tu:object_r:system_lib_file:s0\n"
        "/system/app(/.*)?\tu:object_r:system_file:s0\n"
        "/vendor/bin(/.*)?\tu:object_r:vendor_file:s0\n"
        "/vendor/lib64(/.*)?\tu:object_r:vendor_file:s0\n"
        "/data(/.*)?\tu:object_r:system_data_file:s0\n"
        "/apex(/.*)?\tu:object_r:system_file:s0\n");
    put(dir, "plat_property_contexts",
        "ro.\tu:object_r:system_prop:s0\n"
        "persist.\tu:object_r:system_prop:s0\n"
        "sys.\tu:object_r:system_prop:s0\n"
        "debug.\tu:object_r:debug_prop:s0\n"
        "vendor.\tu:object_r:vendor_default_prop:s0\n"
        "*.default\ts0\n");
    put(dir, "config",
        "# 宿主内核负责真正的强制；guest 侧按 permissive 查询\n"
        "SELINUX=permissive\n");
    printf("SELinux 上下文表已生成：%s\n", dir);
    return 0;
}
