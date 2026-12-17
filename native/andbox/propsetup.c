/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * propsetup —— 给容器里的 guest 造一个可 mmap 的属性区。
 *
 * bionic 启动早期一定会 mmap /dev/__properties__/properties_serial 与各 context
 * 文件，宿主 /dev 不可写，于是 andbox 把 /dev/__properties__ 前缀改写进盒子；
 * 这里负责在盒子里生成这些文件：头部字段与 bionic 的 prop_area 一致，
 * 数据区放一个空的 trie 根节点（没有属性，但结构合法）。
 *
 * 用法: propsetup <盒子根目录>
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>

#define PROP_AREA_MAGIC   0x504f5250u   /* 'PROP' */
#define PROP_AREA_VERSION 0xfc6ed0ab
#define PROP_AREA_SIZE    (128 * 1024)

struct prop_area {
    uint32_t bytes_used;
    uint32_t serial;
    uint32_t magic;
    uint32_t version;
    uint32_t reserved[28];
    /* data[] 紧随其后 */
};

/* bionic 的 trie 根：magic 之后就是 trie_node 数组，root 在 data 偏移 0。 */
static void build_area(unsigned char *buf, size_t size)
{
    memset(buf, 0, size);
    struct prop_area *a = (struct prop_area *)buf;
    a->magic = PROP_AREA_MAGIC;
    a->version = PROP_AREA_VERSION;
    a->serial = 1;
    /* data 从 header 之后开始；空 trie：一个 4 字节的根节点（namelen=0，无子节点）。 */
    size_t data_off = sizeof(struct prop_area);
    uint16_t *root = (uint16_t *)(buf + data_off);
    root[0] = 0;          /* namelen */
    root[1] = 0;          /* 第一个子节点索引 = 0，表示没有 */
    root[2] = 0;
    a->bytes_used = (uint32_t)(data_off + 8);
}

static int write_file(const char *path, const void *buf, size_t len)
{
    FILE *f = fopen(path, "wb");
    if (!f) return -1;
    size_t n = fwrite(buf, 1, len, f);
    fclose(f);
    return n == len ? 0 : -1;
}

int main(int argc, char **argv)
{
    if (argc < 2) { fprintf(stderr, "用法: %s <盒子根目录>\n", argv[0]); return 2; }
    char dir[4096];
    char dev[4096];
    snprintf(dev, sizeof dev, "%s/dev", argv[1]);
    if (mkdir(dev, 0755) != 0 && errno != EEXIST) { perror("mkdir dev"); return 1; }
    snprintf(dir, sizeof dir, "%s/dev/__properties__", argv[1]);
    if (mkdir(dir, 0755) != 0 && errno != EEXIST) { perror("mkdir props"); return 1; }

    unsigned char *area = calloc(1, PROP_AREA_SIZE);
    if (!area) return 1;
    build_area(area, PROP_AREA_SIZE);

    /* properties_serial 只有 8 字节：serial + 保留。 */
    char path[4352];
    struct { uint32_t serial; uint32_t reserved; } serial = { 1, 0 };
    snprintf(path, sizeof path, "%s/properties_serial", dir);
    if (write_file(path, &serial, sizeof serial) != 0) { perror("serial"); return 1; }

    /* bionic 会遍历这些 context 文件，缺一个就报错，所以按 AOSP 的默认集合生成。 */
    const char *contexts[] = {
        "u:object_r:default_prop:s0",
        "u:object_r:system_prop:s0",
        "u:object_r:vendor_default_prop:s0",
        "u:object_r:exported_default_prop:s0",
        "u:object_r:exported_system_prop:s0",
        "u:object_r:shell_prop:s0",
        "u:object_r:debug_prop:s0",
        NULL
    };
    for (int i = 0; contexts[i]; i++) {
        snprintf(path, sizeof path, "%s/%s", dir, contexts[i]);
        if (write_file(path, area, PROP_AREA_SIZE) != 0) { perror("context"); return 1; }
    }
    /* property_info：Android 9+ 的上下文索引，空文件也能被打开。 */
    snprintf(path, sizeof path, "%s/property_info", dir);
    write_file(path, area, 64);

    printf("属性区已生成：%s（%d 个 context）\n", dir, 7);
    free(area);
    return 0;
}