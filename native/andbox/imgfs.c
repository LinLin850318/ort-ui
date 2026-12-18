/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * imgfs —— 直接从 system.img 里把 /system/bin、/system/lib64 捞进盒子。
 *
 * 不 mount、不要 root：普通应用没有 mount 权限，也打不开 loop 设备，所以这里
 * 自己读文件系统元数据，按路径前缀把文件搬出来。
 *
 * 支持
 *   Android sparse（0xed26ff3a：RAW / FILL / DONT_CARE / CRC32）
 *   ext4（extent 树、目录项、快符号链接、64bit 组描述符、metadata_csum 目录项、
 *         带洞文件按零填充）
 *
 * 用法
 *   imgfs info    <img>
 *   imgfs ls      <img> <路径>
 *   imgfs extract <img> <路径前缀> <输出目录> [--all] [--keep-mode]
 *   imgfs cat     <img> <路径>
 *
 * 例
 *   imgfs extract system.img /system ./box --all
 *   imgfs extract system.img /system/bin ./box/system/bin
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

typedef uint8_t u8; typedef uint16_t u16; typedef uint32_t u32; typedef uint64_t u64;

/* ---------------- sparse ---------------- */

#define SPARSE_MAGIC 0xed26ff3a
#define CHUNK_RAW  0xCAC1
#define CHUNK_FILL 0xCAC2
#define CHUNK_SKIP 0xCAC3
#define CHUNK_CRC  0xCAC4

struct chunk { u64 out_off, out_len, file_off; u32 type, fill; };
static struct chunk *g_ch;
static int g_nch, g_sparse, g_fd = -1;
static u64 g_size;

static int pread_exact(int fd, void *b, size_t n, u64 off)
{
    size_t got = 0;
    while (got < n) {
        ssize_t r = pread(fd, (u8 *)b + got, n - got, (off_t)(off + got));
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int sparse_load(void)
{
    /* sparse 头 28 字节：magic(4) major(2) minor(2) file_hdr(2) chunk_hdr(2)
     * blk(4) total_blks(4) total_chunks(4) checksum(4) */
    u32 h[7];
    if (pread_exact(g_fd, h, sizeof h, 0) != 0) return -1;
    if (h[0] != SPARSE_MAGIC) return 1;
    u32 file_hdr = h[2] & 0xffff, chunk_hdr = h[2] >> 16;
    u32 blk = h[3], total_chunks = h[5];
    if (!total_chunks || total_chunks > 10000000) return -1;
    g_ch = calloc(total_chunks + 1, sizeof(struct chunk));
    if (!g_ch) return -1;
    u64 pos = file_hdr, out = 0;
    for (u32 i = 0; i < total_chunks; i++) {
        u32 c[3];
        if (pread_exact(g_fd, c, sizeof c, pos) != 0) return -1;
        struct chunk *k = &g_ch[g_nch++];
        k->type = c[0] & 0xffff;          /* 低 16 位是类型，高 16 位保留 */
        k->out_off = out;
        k->out_len = (u64)blk * c[1];      /* c[1] = chunk_sz（块数） */
        k->file_off = pos + chunk_hdr;
        if (k->type == CHUNK_FILL && pread_exact(g_fd, &k->fill, 4, k->file_off) != 0) return -1;
        pos += c[2];                       /* c[2] = total_sz（字节，含头） */
        out += k->out_len;
    }
    g_size = out;
    g_sparse = 1;
    return 0;
}

static int img_read(void *buf, size_t n, u64 off)
{
    if (!g_sparse) return pread_exact(g_fd, buf, n, off);
    size_t done = 0;
    while (done < n) {
        u64 cur = off + done;
        struct chunk *k = NULL;
        int lo = 0, hi = g_nch - 1;
        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            if (cur < g_ch[mid].out_off) hi = mid - 1;
            else if (cur >= g_ch[mid].out_off + g_ch[mid].out_len) lo = mid + 1;
            else { k = &g_ch[mid]; break; }
        }
        if (!k) return -1;
        u64 in = cur - k->out_off, avail = k->out_len - in;
        size_t take = avail < (n - done) ? (size_t)avail : (n - done);
        if (k->type == CHUNK_RAW) {
            if (pread_exact(g_fd, (u8 *)buf + done, take, k->file_off + in) != 0) return -1;
        } else if (k->type == CHUNK_FILL) {
            memset((u8 *)buf + done, (int)(k->fill & 0xff), take);
        } else {
            memset((u8 *)buf + done, 0, take);
        }
        done += take;
    }
    return 0;
}

/* ---------------- ext4 ---------------- */

struct sb {
    u32 inodes_count, blocks_lo, first_data_block, log_bs, blocks_per_group;
    u32 inodes_per_group, inode_size, desc_size;
    u64 blocks;
    u16 incompat, ro_compat;
    char volume[17];
    u32 block_size;
};

static struct sb g_sb;
static u64 g_gd_off;

#define FEAT_INCOMPAT_64BIT 0x80
#define FEAT_RO_COMPAT_METADATA_CSUM 0x400
#define EXTENTS_FL 0x00080000

static int ext4_load(void)
{
    u8 b[1024];
    if (img_read(b, sizeof b, 1024) != 0) return -1;
    u16 magic; memcpy(&magic, b + 0x38, 2);
    if (magic != 0xEF53) return -1;

    memcpy(&g_sb.inodes_count, b + 0x00, 4);
    memcpy(&g_sb.blocks_lo, b + 0x04, 4);
    memcpy(&g_sb.first_data_block, b + 0x14, 4);
    memcpy(&g_sb.log_bs, b + 0x18, 4);
    memcpy(&g_sb.blocks_per_group, b + 0x20, 4);
    memcpy(&g_sb.inodes_per_group, b + 0x28, 4);
    memcpy(&g_sb.inode_size, b + 0x58, 2);
    memcpy(&g_sb.incompat, b + 0x60, 2);
    memcpy(&g_sb.ro_compat, b + 0x64, 2);
    memcpy(g_sb.volume, b + 0x78, 16);
    g_sb.volume[16] = 0;

    u16 desc = 32;
    memcpy(&desc, b + 0xFE, 2);
    g_sb.desc_size = ((g_sb.incompat & FEAT_INCOMPAT_64BIT) && desc >= 64) ? 64 : 32;

    if (g_sb.log_bs > 6) return -1;
    g_sb.block_size = 1024u << g_sb.log_bs;
    g_sb.blocks = g_sb.blocks_lo;
    if (g_sb.desc_size == 64) {
        u32 hi = 0;
        memcpy(&hi, b + 0x150, 4);
        g_sb.blocks |= ((u64)hi) << 32;
    }
    g_gd_off = (u64)(g_sb.first_data_block + 1) * g_sb.block_size;
    if (!g_sb.inode_size || g_sb.inode_size > 4096) g_sb.inode_size = 256;
    return 0;
}

struct inode {
    u32 ino;
    u16 mode;
    u64 size;
    u32 flags;
    u32 blocks;
    u8 raw[256];
};

static u64 itab_block[4096];
static u8  itab_have[4096];

static int inode_read(u32 ino, struct inode *out)
{
    if (!ino || ino > g_sb.inodes_count) return -1;
    u32 group = (ino - 1) / g_sb.inodes_per_group;
    u32 idx = (ino - 1) % g_sb.inodes_per_group;
    if (group >= 4096) return -1;
    if (!itab_have[group]) {
        u8 gd[64];
        memset(gd, 0, sizeof gd);
        if (img_read(gd, g_sb.desc_size, g_gd_off + (u64)group * g_sb.desc_size) != 0) return -1;
        u32 lo; memcpy(&lo, gd + 8, 4);
        u64 blk = lo;
        if (g_sb.desc_size == 64) {
            u32 hi; memcpy(&hi, gd + 0x28, 4);
            blk |= ((u64)hi) << 32;
        }
        itab_block[group] = blk;
        itab_have[group] = 1;
    }
    u64 off = itab_block[group] * g_sb.block_size + (u64)idx * g_sb.inode_size;
    memset(out, 0, sizeof *out);
    size_t want = g_sb.inode_size > 256 ? 256 : g_sb.inode_size;
    if (img_read(out->raw, want, off) != 0) return -1;
    memcpy(&out->mode, out->raw + 0x00, 2);
    u32 size_lo; memcpy(&size_lo, out->raw + 0x04, 4);
    memcpy(&out->flags, out->raw + 0x20, 4);
    memcpy(&out->blocks, out->raw + 0x1C, 4);
    u32 size_hi = 0;
    memcpy(&size_hi, out->raw + 0x6C, 4);
    out->size = S_ISREG(out->mode) ? (size_lo | ((u64)size_hi << 32)) : size_lo;
    out->ino = ino;
    return 0;
}

typedef int (*extent_cb)(u64 logical, u64 phys, u64 len, int uninit, void *ctx);

#define EXT_MAGIC 0xF30A

static int walk_extents(const u8 *node, extent_cb cb, void *ctx, int depth_limit)
{
    u16 magic, entries, max, depth;
    memcpy(&magic, node, 2);
    if (magic != EXT_MAGIC) return -1;
    memcpy(&entries, node + 2, 2);
    memcpy(&max, node + 4, 2);
    memcpy(&depth, node + 6, 2);
    if (entries > max || entries > 340) return -1;
    const u8 *e = node + 12;
    for (u16 i = 0; i < entries; i++, e += 12) {
        u32 ee_block, lo;
        u16 ee_len, hi;
        memcpy(&ee_block, e, 4);
        memcpy(&ee_len, e + 4, 2);
        if (depth > 0) {
            memcpy(&lo, e + 4, 4);
            memcpy(&hi, e + 8, 2);
            u64 child = lo | ((u64)hi << 32);
            if (depth_limit <= 0) return -1;
            u8 *buf = malloc(g_sb.block_size);
            if (!buf) return -1;
            if (img_read(buf, g_sb.block_size, child * g_sb.block_size) != 0) { free(buf); return -1; }
            int r = walk_extents(buf, cb, ctx, depth_limit - 1);
            free(buf);
            if (r != 0) return r;
        } else {
            memcpy(&hi, e + 6, 2);
            memcpy(&lo, e + 8, 4);
            u64 phys = lo | ((u64)hi << 32);
            u32 len = ee_len;
            int uninit = 0;
            if (len > 32768) { uninit = 1; len -= 32768; }
            if (!len) len = 32768;
            if (cb((u64)ee_block, phys, len, uninit, ctx) != 0) return -1;
        }
    }
    return 0;
}

/* ---------------- 目录 ---------------- */

struct dir_ent { char name[300]; u32 ino; u8 type; };
typedef int (*ent_cb)(struct dir_ent *e, void *ctx);

struct dirwalk {
    u8 *blk;
    int meta_csum;
    ent_cb on_entry;
    void *ctx;
};

static int dir_block_cb(u64 logical, u64 phys, u64 len, int uninit, void *v)
{
    (void)logical;
    struct dirwalk *w = v;
    u32 bs = g_sb.block_size;
    for (u64 i = 0; i < len; i++) {
        if (uninit) continue;
        if (img_read(w->blk, bs, (phys + i) * bs) != 0) return -1;
        u32 pos = 0;
        while (pos + 12 <= bs) {
            u32 ino; u16 rec; u8 nl, ft;
            memcpy(&ino, w->blk + pos, 4);
            memcpy(&rec, w->blk + pos + 4, 2);
            if (!rec || pos + rec > bs) break;
            if (w->meta_csum) {
                u16 nl16; memcpy(&nl16, w->blk + pos + 6, 2);
                nl = (u8)(nl16 & 0xff);
                ft = (u8)((nl16 >> 8) & 0xff);
            } else {
                nl = w->blk[pos + 6];
                ft = w->blk[pos + 7];
            }
            if (ino && nl && nl < 256) {
                struct dir_ent e;
                memset(&e, 0, sizeof e);
                memcpy(e.name, w->blk + pos + 8, nl);
                e.name[nl] = 0;
                e.ino = ino; e.type = ft;
                if (w->on_entry(&e, w->ctx) != 0) return 1;
            }
            pos += rec;
        }
    }
    return 0;
}

static int dir_iterate(struct inode *d, ent_cb on_entry, void *ctx)
{
    if (!S_ISDIR(d->mode)) return -1;
    struct dirwalk w;
    w.blk = malloc(g_sb.block_size);
    if (!w.blk) return -1;
    w.meta_csum = (g_sb.ro_compat & FEAT_RO_COMPAT_METADATA_CSUM) != 0;
    w.on_entry = on_entry;
    w.ctx = ctx;
    int r;
    if (d->flags & EXTENTS_FL) r = walk_extents((u8 *)d->raw + 0x28, dir_block_cb, &w, 4);
    else {
        r = 0;
        for (int i = 0; i < 12 && r == 0; i++) {
            u32 b; memcpy(&b, d->raw + 0x28 + i * 4, 4);
            if (!b) break;
            r = dir_block_cb(i, b, 1, 0, &w);
        }
    }
    free(w.blk);
    return r;
}

struct find_ctx { const char *n; u32 found; };
static int find_entry(struct dir_ent *e, void *v)
{
    struct find_ctx *f = v;
    if (!strcmp(e->name, f->n)) { f->found = e->ino; return 1; }
    return 0;
}

static int lookup(u32 dir_ino, const char *name, u32 *out)
{
    struct inode d;
    if (inode_read(dir_ino, &d) != 0) return -1;
    struct find_ctx f = { name, 0 };
    dir_iterate(&d, find_entry, &f);
    if (!f.found) return -1;
    *out = f.found;
    return 0;
}

static int resolve(const char *path, u32 *out)
{
    u32 cur = 2;
    char tmp[1024];
    snprintf(tmp, sizeof tmp, "%s", path);
    char *save = NULL;
    for (char *p = strtok_r(tmp, "/", &save); p; p = strtok_r(NULL, "/", &save)) {
        if (!strcmp(p, ".")) continue;
        if (!strcmp(p, "..")) { cur = 2; continue; }
        u32 next;
        if (lookup(cur, p, &next) != 0) return -1;
        cur = next;
    }
    *out = cur;
    return 0;
}

/* ---------------- 输出 ---------------- */

struct copy_ctx { int out_fd; u64 size; };

#define COPY_CHUNK (1u << 20)

static int copy_extent(u64 logical, u64 phys, u64 len, int uninit, void *vctx)
{
    struct copy_ctx *c = vctx;
    u64 start = logical * g_sb.block_size;
    u64 bytes = len * g_sb.block_size;
    if (start >= c->size) return 0;
    if (start + bytes > c->size) bytes = c->size - start;
    u8 *buf = malloc(COPY_CHUNK);
    if (!buf) return -1;
    u64 done = 0;
    while (done < bytes) {
        size_t take = (bytes - done) > COPY_CHUNK ? COPY_CHUNK : (size_t)(bytes - done);
        if (uninit) memset(buf, 0, take);
        else if (img_read(buf, take, phys * g_sb.block_size + done) != 0) { free(buf); return -1; }
        if (pwrite(c->out_fd, buf, take, (off_t)(start + done)) != (ssize_t)take) { free(buf); return -1; }
        done += take;
    }
    free(buf);
    return 0;
}

struct gulp_ctx { u8 *dst; u64 cap, got; };
static int gulp_extent(u64 logical, u64 phys, u64 len, int uninit, void *v)
{
    struct gulp_ctx *g = v;
    u64 start = logical * g_sb.block_size;
    u64 bytes = len * g_sb.block_size;
    if (start >= g->cap) return 0;
    if (start + bytes > g->cap) bytes = g->cap - start;
    if (!uninit) {
        if (img_read(g->dst + start, bytes, phys * g_sb.block_size) != 0) return -1;
    } else memset(g->dst + start, 0, bytes);
    if (start + bytes > g->got) g->got = start + bytes;
    return 0;
}

static void mkdirs(const char *p)
{
    char t[2048];
    snprintf(t, sizeof t, "%s", p);
    for (char *q = t + 1; *q; q++) {
        if (*q != '/') continue;
        *q = 0; mkdir(t, 0755); *q = '/';
    }
    mkdir(t, 0755);
}

static int g_keep_mode;
static int extract_dir(u32 ino, const char *out_dir);

static int dump_inode(u32 ino, const char *out_path)
{
    struct inode n;
    if (inode_read(ino, &n) != 0) return -1;

    if (S_ISDIR(n.mode)) return extract_dir(ino, out_path);

    if (S_ISLNK(n.mode)) {
        char target[1024];
        memset(target, 0, sizeof target);
        if (n.size < 60 && n.blocks == 0) {
            memcpy(target, n.raw + 0x28, n.size > 1023 ? 1023 : (size_t)n.size);
        } else if (n.size < 1023) {
            u8 tmp[1024];
            memset(tmp, 0, sizeof tmp);
            if (n.flags & EXTENTS_FL) {
                struct gulp_ctx g = { tmp, n.size, 0 };
                walk_extents((u8 *)n.raw + 0x28, gulp_extent, &g, 4);
            }
            memcpy(target, tmp, n.size > 1023 ? 1023 : (size_t)n.size);
        }
        unlink(out_path);
        if (symlink(target, out_path) != 0) {
            FILE *f = fopen(out_path, "w");
            if (f) { fprintf(f, "%s\n", target); fclose(f); }
        }
        return 0;
    }
    if (!S_ISREG(n.mode)) return 0;   /* 设备/管道/套接字跳过 */

    int fd = open(out_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) { fprintf(stderr, "%s: %s\n", out_path, strerror(errno)); return -1; }
    struct copy_ctx c = { fd, n.size };
    int r = 0;
    if (n.size) {
        if (n.flags & EXTENTS_FL) r = walk_extents((u8 *)n.raw + 0x28, copy_extent, &c, 4);
        else {
            u8 *buf = malloc(g_sb.block_size);
            u64 left = n.size, written = 0;
            for (int i = 0; i < 12 && left; i++) {
                u32 b; memcpy(&b, n.raw + 0x28 + i * 4, 4);
                if (!b) break;
                size_t take = left > g_sb.block_size ? g_sb.block_size : (size_t)left;
                if (img_read(buf, take, (u64)b * g_sb.block_size) != 0) { r = -1; break; }
                if (pwrite(fd, buf, take, (off_t)written) != (ssize_t)take) { r = -1; break; }
                written += take; left -= take;
            }
            free(buf);
        }
    }
    close(fd);
    if (n.mode & 0111) chmod(out_path, 0755);
    else if (g_keep_mode) chmod(out_path, n.mode & 0777);
    else chmod(out_path, 0644);
    return r;
}

struct extract_ctx { const char *out_dir; int *ok, *skip, all; };

static int extract_entry(struct dir_ent *e, void *v)
{
    struct extract_ctx *x = v;
    if (!strcmp(e->name, ".") || !strcmp(e->name, "..")) return 0;
    struct inode c;
    if (inode_read(e->ino, &c) != 0) return 0;
    char sub[2048];
    snprintf(sub, sizeof sub, "%s/%s", x->out_dir, e->name);
    if (!x->all && S_ISREG(c.mode) && !(c.mode & 0111)) { (*x->skip)++; return 0; }
    if (dump_inode(e->ino, sub) == 0) (*x->ok)++;
    else (*x->skip)++;
    return 0;
}

static int extract_dir(u32 ino, const char *out_dir)
{
    mkdirs(out_dir);
    struct inode d;
    if (inode_read(ino, &d) != 0) return -1;
    int ok = 0, skip = 0;
    struct extract_ctx x = { out_dir, &ok, &skip, 1 };
    dir_iterate(&d, extract_entry, &x);
    return 0;
}

/* ---------------- 命令 ---------------- */

struct list { struct dir_ent e[4096]; int n; };
static int collect_entry(struct dir_ent *e, void *v)
{
    struct list *l = v;
    if (l->n < 4096) l->e[l->n++] = *e;
    return 0;
}

static int open_img(const char *path)
{
    g_fd = open(path, O_RDONLY);
    if (g_fd < 0) { perror(path); return -1; }
    struct stat st;
    if (fstat(g_fd, &st) != 0) return -1;
    g_size = (u64)st.st_size;
    if (sparse_load() < 0) { fprintf(stderr, "sparse 头解析失败\n"); return -1; }
    if (ext4_load() != 0) return -1;
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "用法: %s info <img> | ls <img> <path> | extract <img> <前缀> <输出目录> [--all] [--keep-mode] | cat <img> <path>\n", argv[0]);
        return 2;
    }
    if (open_img(argv[2]) != 0) {
        fprintf(stderr, "不是 ext4 / sparse-ext4：%s\n", argv[2]);
        return 1;
    }

    if (!strcmp(argv[1], "info")) {
        printf("%s ext4 block=%u inodes=%u blocks=%llu inode_size=%u desc=%u 卷标=%s\n",
               g_sparse ? "sparse" : "raw", g_sb.block_size, g_sb.inodes_count,
               (unsigned long long)g_sb.blocks, g_sb.inode_size, g_sb.desc_size, g_sb.volume);
        return 0;
    }

    if (argc < 4) { fprintf(stderr, "缺路径\n"); return 2; }

    if (!strcmp(argv[1], "ls")) {
        u32 ino;
        if (resolve(argv[3], &ino) != 0) { fprintf(stderr, "没有 %s\n", argv[3]); return 1; }
        struct inode d;
        if (inode_read(ino, &d) != 0) return 1;
        if (!S_ISDIR(d.mode)) { fprintf(stderr, "%s 不是目录\n", argv[3]); return 1; }
        struct list *L = calloc(1, sizeof *L);
        if (!L) return 1;
        dir_iterate(&d, collect_entry, L);
        for (int i = 0; i < L->n; i++) {
            struct dir_ent *e = &L->e[i];
            if (!strcmp(e->name, ".") || !strcmp(e->name, "..")) continue;
            struct inode c;
            char t = '?';
            unsigned long long sz = 0;
            if (inode_read(e->ino, &c) == 0) {
                sz = (unsigned long long)c.size;
                if (S_ISDIR(c.mode)) t = 'd';
                else if (S_ISLNK(c.mode)) t = 'l';
                else if (S_ISREG(c.mode)) t = (c.mode & 0111) ? 'x' : '-';
            }
            printf("%c %10llu  %s\n", t, sz, e->name);
        }
        free(L);
        return 0;
    }

    if (!strcmp(argv[1], "extract")) {
        if (argc < 5) { fprintf(stderr, "缺输出目录\n"); return 2; }
        const char *prefix = argv[3], *out = argv[4];
        int all = 0;
        for (int i = 5; i < argc; i++) {
            if (!strcmp(argv[i], "--all")) all = 1;
            if (!strcmp(argv[i], "--keep-mode")) g_keep_mode = 1;
        }
        u32 ino;
        if (resolve(prefix, &ino) != 0) { fprintf(stderr, "镜像里没有 %s\n", prefix); return 1; }
        struct inode d;
        inode_read(ino, &d);
        mkdirs(out);
        if (!S_ISDIR(d.mode)) {
            const char *base = strrchr(prefix, '/');
            char sub[2048];
            snprintf(sub, sizeof sub, "%s/%s", out, base ? base + 1 : prefix);
            if (dump_inode(ino, sub) != 0) return 1;
            printf("%s -> %s\n", prefix, sub);
            return 0;
        }
        struct list *L = calloc(1, sizeof *L);
        if (!L) return 1;
        dir_iterate(&d, collect_entry, L);
        int ok = 0, skip = 0;
        for (int i = 0; i < L->n; i++) {
            struct dir_ent *e = &L->e[i];
            if (!strcmp(e->name, ".") || !strcmp(e->name, "..")) continue;
            struct inode c;
            if (inode_read(e->ino, &c) != 0) continue;
            if (!all && S_ISREG(c.mode) && !(c.mode & 0111)) { skip++; continue; }
            char sub[2048];
            snprintf(sub, sizeof sub, "%s/%s", out, e->name);
            if (dump_inode(e->ino, sub) == 0) ok++; else skip++;
        }
        free(L);
        printf("解出 %d 项，跳过 %d 项%s\n", ok, skip, all ? "" : "（--all 可连不可执行的也解）");
        return 0;
    }

    if (!strcmp(argv[1], "cat")) {
        u32 ino;
        if (resolve(argv[3], &ino) != 0) { fprintf(stderr, "没有 %s\n", argv[3]); return 1; }
        struct inode n;
        inode_read(ino, &n);
        if (!S_ISREG(n.mode)) { fprintf(stderr, "不是普通文件\n"); return 1; }
        struct copy_ctx c = { 1, n.size };
        if (n.flags & EXTENTS_FL) walk_extents((u8 *)n.raw + 0x28, copy_extent, &c, 4);
        return 0;
    }

    fprintf(stderr, "未知命令 %s\n", argv[1]);
    return 2;
}