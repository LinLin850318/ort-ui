/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * superimg —— 解 Android 动态分区（super.img）
 *
 * 从 Android 10 起，system / vendor / product 不再是各自独立的分区镜像，
 * 统统塞进一个 super.img，靠 liblp 元数据描述「逻辑分区 → 物理 extent」。
 * 普通应用既 mount 不了也没 root，所以这里直接读 metadata、按 extent 把
 * 指定逻辑分区原样拷成一个独立 img，后面就能交给 imgfs / erofs 接着解。
 *
 * 支持
 *   lp metadata（geometry + 双 slot、LINEAR / ZERO 两种 extent）
 *
 * 用法
 *   superimg info    <super.img>
 *   superimg list    <super.img>
 *   superimg extract <super.img> <分区名> <输出.img>
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>

typedef uint8_t u8; typedef uint16_t u16; typedef uint32_t u32; typedef uint64_t u64;

#define LP_METADATA_GEOMETRY_MAGIC 0x616c4467u
#define LP_METADATA_HEADER_MAGIC   0x414C5030u
#define LP_SECTOR_SIZE 512
#define GEOMETRY_STRUCT_SIZE 52
#define HEADER_STRUCT_SIZE 256

struct table_desc { u32 offset, num_entries, entry_size; };

struct partition {
    char name[37];
    u32 attributes;
    u32 first_extent_index;
    u32 num_extents;
    u32 group_index;
};

struct extent {
    u64 num_sectors;
    u32 target_type;   /* 0 = LINEAR, 1 = ZERO */
    u64 target_data;   /* LINEAR 时是物理 sector 偏移 */
    u32 target_source;
};

static int g_fd = -1;
static u64 g_file_size;

static int pread_exact(void *b, size_t n, u64 off)
{
    size_t got = 0;
    while (got < n) {
        ssize_t r = pread(g_fd, (u8 *)b + got, n - got, (off_t)(off + got));
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

struct super_meta {
    int ok;
    u32 max_size;
    u32 slot_count;
    u32 slot_used;
    u64 meta_off;
    struct table_desc tp;          /* partitions */
    struct table_desc te;          /* extents */
    struct partition *parts;
    struct extent *exts;
    u32 nparts, nexts;
};

static int parse_slot(struct super_meta *m, u64 off)
{
    u8 hdr[HEADER_STRUCT_SIZE];
    if (pread_exact(hdr, sizeof hdr, off) != 0) return -1;
    u32 magic;
    memcpy(&magic, hdr, 4);
    if (magic != LP_METADATA_HEADER_MAGIC) return -1;

    u16 major, minor;
    u32 header_size, tables_size;
    memcpy(&major, hdr + 4, 2);
    memcpy(&minor, hdr + 6, 2);
    memcpy(&header_size, hdr + 8, 4);
    memcpy(&tables_size, hdr + 16, 4);
    if (header_size < HEADER_STRUCT_SIZE) return -1;

    struct table_desc p, e, g, b;
    memcpy(&p, hdr + 24, sizeof p);
    memcpy(&e, hdr + 36, sizeof e);
    memcpy(&g, hdr + 48, sizeof g);
    memcpy(&b, hdr + 60, sizeof b);
    (void)g; (void)b;

    if (p.num_entries > 256 || e.num_entries > 8192) return -1;
    if (p.entry_size < 52) return -1;
    if (e.entry_size < 32) return -1;   /* 结构体带对齐，实际是 32 字节 */

    u64 tables_base = off + header_size;
    struct partition *parts = (struct partition *)calloc(p.num_entries ? p.num_entries : 1, sizeof(*parts));
    struct extent *exts = (struct extent *)calloc(e.num_entries ? e.num_entries : 1, sizeof(*exts));
    if (!parts || !exts) { free(parts); free(exts); return -1; }

    for (u32 i = 0; i < p.num_entries; i++) {
        u8 raw[256];
        if (pread_exact(raw, p.entry_size, tables_base + p.offset + (u64)i * p.entry_size) != 0) {
            free(parts); free(exts); return -1;
        }
        memcpy(parts[i].name, raw, 36);
        parts[i].name[36] = 0;
        memcpy(&parts[i].attributes, raw + 36, 4);
        memcpy(&parts[i].first_extent_index, raw + 40, 4);
        memcpy(&parts[i].num_extents, raw + 44, 4);
        memcpy(&parts[i].group_index, raw + 48, 4);
    }
    for (u32 i = 0; i < e.num_entries; i++) {
        u8 raw[128];
        if (pread_exact(raw, e.entry_size, tables_base + e.offset + (u64)i * e.entry_size) != 0) {
            free(parts); free(exts); return -1;
        }
        memcpy(&exts[i].num_sectors, raw, 8);
        memcpy(&exts[i].target_type, raw + 8, 4);
        memcpy(&exts[i].target_data, raw + 16, 8);
        memcpy(&exts[i].target_source, raw + 24, 4);
    }

    if (m->parts) free(m->parts);
    if (m->exts) free(m->exts);
    m->parts = parts; m->exts = exts;
    m->nparts = p.num_entries; m->nexts = e.num_entries;
    m->tp = p; m->te = e;
    m->ok = 1;
    m->meta_off = off;
    (void)major; (void)minor; (void)tables_size;
    return 0;
}

static struct super_meta g_meta;

static int load_meta(const char *path)
{
    g_fd = open(path, O_RDONLY | O_CLOEXEC);
    if (g_fd < 0) { fprintf(stderr, "打不开 %s: %s\n", path, strerror(errno)); return -1; }
    off_t sz = lseek(g_fd, 0, SEEK_END);
    g_file_size = (u64)sz;
    if (g_file_size < 4096 * 4) { fprintf(stderr, "文件太小，不是 super.img\n"); return -1; }

    struct super_meta m;
    memset(&m, 0, sizeof m);
    u8 geo[GEOMETRY_STRUCT_SIZE];
    if (pread_exact(geo, sizeof geo, 0) != 0) return -1;
    u32 gm;
    memcpy(&gm, geo, 4);
    if (gm != LP_METADATA_GEOMETRY_MAGIC) { fprintf(stderr, "不是 super.img（geometry magic 不符）\n"); return -1; }
    /* LpMetadataGeometry: magic, struct_size, checksum, metadata_max_size, metadata_slot_count */
    memcpy(&m.max_size, geo + 12, 4);
    memcpy(&m.slot_count, geo + 16, 4);
    if (m.slot_count == 0 || m.slot_count > 2) m.slot_count = 2;
    if (m.max_size == 0 || m.max_size > 65536) m.max_size = 65536;

    /* 双 slot：优先能解的；都不行就报错 */
    for (u32 s = 0; s < m.slot_count; s++) {
        u64 off = (u64)4096 * 2 + (u64)s * m.max_size;
        if (off + HEADER_STRUCT_SIZE > g_file_size) continue;
        if (parse_slot(&m, off) == 0) { m.slot_used = s; break; }
    }
    if (!m.ok) { fprintf(stderr, "super.img 元数据解析失败（两个 slot 都不合法）\n"); return -1; }
    g_meta = m;
    return 0;
}

static void print_info(void)
{
    printf("super.img: %llu 字节, metadata slot=%u max=%u\n",
           (unsigned long long)g_file_size, g_meta.slot_used, g_meta.max_size);
    printf("逻辑分区 %u 个, extent %u 项\n", g_meta.nparts, g_meta.nexts);
}

static void list_parts(void)
{
    for (u32 i = 0; i < g_meta.nparts; i++) {
        struct partition *p = &g_meta.parts[i];
        u64 sectors = 0;
        for (u32 k = 0; k < p->num_extents; k++) {
            u32 ei = p->first_extent_index + k;
            if (ei < g_meta.nexts) sectors += g_meta.exts[ei].num_sectors;
        }
        printf("%-24s %10llu KiB  extents=%u\n", p->name,
               (unsigned long long)(sectors * LP_SECTOR_SIZE / 1024), p->num_extents);
    }
}

static struct partition *find_part(const char *name)
{
    for (u32 i = 0; i < g_meta.nparts; i++)
        if (!strcmp(g_meta.parts[i].name, name)) return &g_meta.parts[i];
    return NULL;
}

static int extract_part(const char *name, const char *out)
{
    struct partition *p = find_part(name);
    if (!p) {
        fprintf(stderr, "没有这个逻辑分区：%s\n", name);
        return -1;
    }
    FILE *f = fopen(out, "wb");
    if (!f) { fprintf(stderr, "写不了 %s: %s\n", out, strerror(errno)); return -1; }
    u8 *buf = (u8 *)malloc(1 << 20);
    u64 written = 0;
    for (u32 k = 0; k < p->num_extents; k++) {
        u32 ei = p->first_extent_index + k;
        if (ei >= g_meta.nexts) break;
        struct extent *e = &g_meta.exts[ei];
        u64 bytes = e->num_sectors * LP_SECTOR_SIZE;
        if (e->target_type == 1) {
            memset(buf, 0, 1 << 20);
            while (bytes) {
                size_t n = bytes > (1 << 20) ? (1 << 20) : (size_t)bytes;
                fwrite(buf, 1, n, f);
                bytes -= n; written += n;
            }
        } else {
            u64 off = e->target_data * LP_SECTOR_SIZE;
            while (bytes) {
                size_t n = bytes > (1 << 20) ? (1 << 20) : (size_t)bytes;
                if (pread_exact(buf, n, off) != 0) {
                    fprintf(stderr, "读 extent 失败 @%llu\n", (unsigned long long)off);
                    free(buf); fclose(f); return -1;
                }
                fwrite(buf, 1, n, f);
                off += n; bytes -= n; written += n;
            }
        }
    }
    free(buf);
    fclose(f);
    printf("已导出 %s -> %s (%llu 字节)\n", name, out, (unsigned long long)written);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "用法: %s info <super.img> | list <super.img> | extract <super.img> <分区> <输出.img>\n", argv[0]);
        return 2;
    }
    if (load_meta(argv[2]) != 0) return 1;
    if (!strcmp(argv[1], "info")) { print_info(); return 0; }
    if (!strcmp(argv[1], "list")) { print_info(); list_parts(); return 0; }
    if (!strcmp(argv[1], "extract")) {
        if (argc < 5) { fprintf(stderr, "extract 需要 <分区> <输出.img>\n"); return 2; }
        return extract_part(argv[3], argv[4]) == 0 ? 0 : 1;
    }
    fprintf(stderr, "未知子命令 %s\n", argv[1]);
    return 2;
}