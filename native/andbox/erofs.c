/* SPDX-License-Identifier: GPL-3.0-or-later */
/* erofs.c — EROFS 只读读取器：不 mount、不 root，直接从 system.img 里取文件
 *
 * 用法：
 *   erofs info    <img>
 *   erofs ls      <img> <目录>           / 或 /system/bin
 *   erofs extract <img> <out> [--keep-mode]   把整棵树落到 out
 *   erofs cat     <img> <文件>
 *
 * 依据 fs/erofs/erofs_fs.h 的盘上结构：
 *   超级块固定 1024；inode 位置 = meta_blkaddr * blksz + 32 * nid
 *   压缩文件的 map header 在 round_up(iloc + inode_size + xattr_size, 8)
 *   索引分两种：8 字节 full index、4B+2B compact index（含 32 字节 pack）
 *   数据簇用 lz4（EROFS 0padding），支持 big pcluster 与 inline pcluster
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/stat.h>

typedef uint8_t u8; typedef uint16_t u16; typedef uint32_t u32; typedef uint64_t u64;

#define L_FLAT_PLAIN 0
#define L_COMPRESSED_FULL 1
#define L_FLAT_INLINE 2
#define L_COMPRESSED_COMPACT 3

#define ADV_COMPACTED_2B 0x0001
#define ADV_BIG_PCLUSTER_1 0x0002
#define ADV_BIG_PCLUSTER_2 0x0004
#define ADV_INLINE_PCLUSTER 0x0008
#define ADV_FRAGMENT_PCLUSTER 0x0020

#define LI_PARTIAL_REF (1 << 15)
#define LI_D0_CBLKCNT (1 << 11)

#define T_PLAIN 0
#define T_HEAD1 1
#define T_NONHEAD 2
#define T_HEAD2 3

static int g_fd = -1;
static u32 g_bs = 4096, g_meta_blk = 0, g_root_nid = 0;
static u32 g_inos = 0;

static u16 rd16(const u8 *p) { return (u16)(p[0] | (p[1] << 8)); }
static u32 rd32(const u8 *p) { return (u32)p[0] | ((u32)p[1] << 8) | ((u32)p[2] << 16) | ((u32)p[3] << 24); }
static u64 rd64(const u8 *p) { return (u64)rd32(p) | ((u64)rd32(p + 4) << 32); }

static int pread_exact(int fd, void *b, size_t n, u64 off)
{
    u8 *p = b;
    while (n) {
        ssize_t r = pread(fd, p, n, (off_t)off);
        if (r <= 0) return -1;
        p += r; n -= (size_t)r; off += (u64)r;
    }
    return 0;
}

struct einode {
    u32 nid;
    u64 off;
    int ver, layout;
    u16 xicount, mode;
    u64 size;
    u32 blkaddr;
    int isz;
    u32 xtail;
    u8 raw[64];
};

static u64 iloc(u32 nid) { return (u64)g_meta_blk * g_bs + (u64)32 * nid; }

static int inode_load(u32 nid, struct einode *in)
{
    memset(in, 0, sizeof(*in));
    in->nid = nid;
    in->off = iloc(nid);
    if (pread_exact(g_fd, in->raw, 32, in->off)) return -1;
    u16 fmt = rd16(in->raw);
    in->ver = fmt & 1;
    in->layout = (fmt >> 1) & 7;
    in->xicount = rd16(in->raw + 2);
    in->mode = rd16(in->raw + 4);
    in->isz = 32;
    if (in->ver == 0) {
        in->size = rd32(in->raw + 8);
        in->blkaddr = rd32(in->raw + 16);
    } else {
        if (pread_exact(g_fd, in->raw, 64, in->off)) return -1;
        in->size = rd64(in->raw + 8);
        in->blkaddr = rd32(in->raw + 16);
        in->isz = 64;
    }
    /* 行内 xattr：0 → 无；n → 12 + 4*(n-1) */
    in->xtail = in->xicount ? (12 + 4 * (in->xicount - 1)) : 0;
    return 0;
}

/* Android 上没有 /tmp，临时文件放 TMPDIR 或当前目录 */
static const char *tmp_path(const char *name)
{
    static char buf[256];
    const char *d = getenv("TMPDIR");
    if (!d || !*d) d = getenv("TMPDIR_LOCAL");
    if (!d || !*d) {
        if (access("/data/local/tmp", W_OK) == 0) d = "/data/local/tmp";
        else d = ".";
    }
    snprintf(buf, sizeof(buf), "%s/%s", d, name);
    return buf;
}

static u64 inline_off(const struct einode *in) { return in->off + in->isz + in->xtail; }
static u64 inline_cap(const struct einode *in)
{
    /* 元数据块在盘上连续：行内数据从 inline_off 起，能占到该块末尾；
     * inode 自身跨块时（iloc%bs + isz > bs），数据落在下一块开头 */
    u64 start = inline_off(in);
    return g_bs - (start % g_bs);
}

/* ---------------- lz4 ---------------- */
/* EROFS 的 lz4 是「每 4K 输出页一段、页尾补零」：
 * 每页取输入页、去掉尾部零得到该页的压缩切片，
 * 匹配可以回引到已经解出的前文（所以 dst 是整段缓冲）。 */
static int lz4_page_decode(const u8 *src, size_t srcsz, u8 *dst, size_t out_pos, size_t cap)
{
    const u8 *ip = src, *iend = src + srcsz;
    size_t out = out_pos, oend = out_pos + cap;
    while (out < oend) {
        if (ip >= iend) return out == out_pos ? -1 : 0;
        unsigned token = *ip++;
        size_t lit = token >> 4;
        if (lit == 15) {
            unsigned s;
            do { if (ip >= iend) return -1; s = *ip++; lit += s; } while (s == 255);
        }
        if ((size_t)(iend - ip) < lit) return -1;
        size_t room = oend - out;
        size_t n = lit < room ? lit : room;
        memcpy(dst + out, ip, n);
        out += n; ip += n;
        if (lit >= room) return 0;
        if (ip + 2 > iend) return out == oend ? 0 : -1;
        unsigned off = (unsigned)ip[0] | ((unsigned)ip[1] << 8);
        ip += 2;
        if (!off || (size_t)off > out) return -1;
        size_t mlen = token & 15;
        if (mlen == 15) {
            unsigned s;
            do { if (ip >= iend) return -1; s = *ip++; mlen += s; } while (s == 255);
        }
        mlen += 4;
        room = oend - out;
        size_t m = mlen < room ? mlen : room;
        const u8 *mp = dst + out - off;
        for (size_t i = 0; i < m; i++) dst[out + i] = mp[i];
        out += m;
        if (mlen >= room) return 0;
    }
    return 0;
}

static int lz4_decode(const u8 *src, size_t srcsz, u8 *dst, size_t dstcap, size_t *out);
static int lz4_decode_win(const u8 *src, size_t srcsz, u8 *dst, size_t base, size_t dstcap, size_t *out)
{
    const u8 *ip = src, *iend = src + srcsz;
    u8 *op = dst + base, *oend = dst + base + dstcap;
    while (ip < iend) {
        unsigned token = *ip++;
        size_t lit = token >> 4;
        if (lit == 15) {
            unsigned s;
            do { if (ip >= iend) break; s = *ip++; lit += s; } while (s == 255);
        }
        if (ip >= iend) break;
        if ((size_t)(iend - ip) < lit) {  /* 输入到尾部，吐完能吐的即可 */
            size_t n2 = (size_t)(iend - ip);
            if (n2 > (size_t)(oend - op)) n2 = (size_t)(oend - op);
            memcpy(op, ip, n2); op += n2; ip += n2;
            break;
        }
        if ((size_t)(oend - op) < lit) lit = (size_t)(oend - op);
        memcpy(op, ip, lit); op += lit; ip += lit;
        if (op >= oend) break;
        if (ip + 2 > iend) break;
        unsigned off = (unsigned)ip[0] | ((unsigned)ip[1] << 8);
        ip += 2;
        if (!off || (size_t)off > (size_t)(op - dst)) {
            if (getenv("EROFS_DEBUG"))
                fprintf(stderr, "  [lz4] 越界回指 off=%u 已出=%zu in@%zu\n",
                        off, (size_t)(op - dst), (size_t)(ip - src));
            return -1;
        }
        size_t mlen = token & 15;
        if (mlen == 15) {
            unsigned s;
            do { if (ip >= iend) return -1; s = *ip++; mlen += s; } while (s == 255);
        }
        mlen += 4;
        if ((size_t)(oend - op) < mlen) mlen = (size_t)(oend - op);
        const u8 *mp = op - off;
        for (size_t i = 0; i < mlen; i++) *op++ = *mp++;
        if (op >= oend) break;
    }
    *out = (size_t)(op - dst - base);
    return 0;
}

static int lz4_decode(const u8 *src, size_t srcsz, u8 *dst, size_t dstcap, size_t *out)
{
    return lz4_decode_win(src, srcsz, dst, 0, dstcap, out);
}

/* ---------------- 压缩索引 ---------------- */
struct lcn {
    int type;
    u16 clusterofs;
    u32 pblk;
    u32 compressedblks;
    u16 delta[2];
    int partial;
};

struct zinfo {
    struct einode *in;
    u16 advise;
    u8 alg[2];
    unsigned lcbits;
    u64 lcsize;
    u64 totalidx;
    u64 ebase;      /* 索引区起点 */
    u16 idata_size;
    u64 idata_off;
};

static int zinfo_load(struct einode *in, struct zinfo *z)
{
    memset(z, 0, sizeof(*z));
    z->in = in;
    u64 hdr = ((in->off + in->isz + in->xtail) + 7) & ~(u64)7;
    u8 h[8];
    if (pread_exact(g_fd, h, 8, hdr)) return -1;
    /* 整文件塞进 packed inode 的情形（最高位标记） */
    if (h[7] >> 7) return -1;
    z->advise = rd16(h + 4);
    z->alg[0] = h[6] & 15;
    z->alg[1] = h[6] >> 4;
    z->lcbits = (u32)(((u8)g_bs - 1) ? 0 : 0);
    z->lcbits = 0;
    /* h_clusterbits 低 4 位是相对 blkszbits 的偏移 */
    unsigned cbits_delta = h[7] & 15;
    u32 blkszbits = 0;
    while ((1u << blkszbits) < g_bs) blkszbits++;
    z->lcbits = blkszbits + cbits_delta;
    z->lcsize = (u64)1 << z->lcbits;
    z->totalidx = (in->size + z->lcsize - 1) / z->lcsize;
    z->ebase = hdr + 8;
    if (z->advise & ADV_INLINE_PCLUSTER)
        z->idata_size = rd16(h + 2);
    if (z->alg[0] != 0 && z->alg[1] != 0) return -2;   /* 只要 lz4 */
    return 0;
}

static unsigned compacted_initial(const struct zinfo *z)
{
    return ((32 - (unsigned)(z->ebase % 32)) / 4) & 7;
}
static u64 compacted_2b_count(const struct zinfo *z)
{
    unsigned ci = compacted_initial(z);
    if (!(z->advise & ADV_COMPACTED_2B) || ci >= z->totalidx) return 0;
    return (z->totalidx - ci) & ~(u64)15;    /* rounddown(...,16) */
}

/* 读 package 里的 4 字节块地址区（位于 pack 末尾） */
static int decode_compact(const struct zinfo *z, u64 lcn, struct lcn *out)
{
    memset(out, 0, sizeof(*out));
    unsigned lcbits = z->lcbits;
    u64 ebase = z->ebase;
    unsigned c4i = compacted_initial(z);
    u64 c2b = compacted_2b_count(z);
    u64 pos = ebase;
    unsigned amort = 2;   /* 4B */
    if (lcn >= c4i) {
        pos += (u64)c4i * 4;
        lcn -= c4i;
        if (lcn < c2b) {
            amort = 1;
        } else {
            pos += c2b * 2;
            lcn -= c2b;
        }
    }
    pos += lcn << amort;
    unsigned vcnt;
    if (amort == 2 && lcbits <= 14) vcnt = 2;
    else if (amort == 1 && lcbits <= 12) vcnt = 16;
    else return -1;

    unsigned packsize = vcnt << amort;
    u64 base = pos & ~(u64)(packsize - 1);
    u8 pack[64];
    if (packsize > sizeof(pack)) return -1;
    if (pread_exact(g_fd, pack, packsize, base)) return -1;

    unsigned lobits = lcbits > 12 ? lcbits : 12;
    unsigned encodebits = ((packsize - 4) * 8) / vcnt;
    unsigned i = (unsigned)((pos - base) >> amort);

    /* 从 pack 里取第 i 个 encodebits 位的值 */
    u32 v = 0;
    {
        unsigned bitpos = encodebits * i;
        u64 tmp = 0;
        for (int k = 0; k < 5; k++) tmp |= (u64)pack[bitpos / 8 + k] << (8 * k);
        v = (u32)((tmp >> (bitpos & 7)) & ((1u << encodebits) - 1));
    }
    unsigned lo = v & ((1u << lobits) - 1);
    int type = (int)((v >> lobits) & 3);
    out->type = type;

    u32 blkbase = rd32(pack + packsize - 4);

    if (type == T_NONHEAD) {
        out->clusterofs = (u16)(1u << lcbits);
        if (lo & LI_D0_CBLKCNT) {
            out->compressedblks = lo & ~LI_D0_CBLKCNT;
            out->delta[0] = 1;
        } else if (i + 1 != vcnt) {
            out->delta[0] = (u16)lo;
        } else {
            /* 包里最后一格存的是到下一个 HEAD 的距离 */
            unsigned prev = 0;
            if (i > 0) {
                unsigned bitpos = encodebits * (i - 1);
                u64 tmp = 0;
                for (int k = 0; k < 5; k++) tmp |= (u64)pack[bitpos / 8 + k] << (8 * k);
                prev = (u32)((tmp >> (bitpos & 7)) & ((1u << encodebits) - 1));
            }
            unsigned plo = prev & ((1u << lobits) - 1);
            int ptype = (int)((prev >> lobits) & 3);
            if (ptype != T_NONHEAD) plo = 0;
            else if (plo & LI_D0_CBLKCNT) plo = 1;
            out->delta[0] = (u16)(plo + 1);
        }
        /* lookahead：扫到下一个 HEAD 的距离 */
        u16 d1 = 0;
        unsigned k = i;
        while (1) {
            int t2;
            unsigned lo2;
            if (k + 1 >= vcnt) { d1 = (u16)(vcnt - 1 - i + 1); break; }
            k++;
            unsigned bitpos = encodebits * k;
            u64 tmp = 0;
            for (int q = 0; q < 5; q++) tmp |= (u64)pack[bitpos / 8 + q] << (8 * q);
            unsigned val = (u32)((tmp >> (bitpos & 7)) & ((1u << encodebits) - 1));
            lo2 = val & ((1u << lobits) - 1);
            t2 = (int)((val >> lobits) & 3);
            if (t2 != T_NONHEAD) { d1 = (u16)(k - i); break; }
            if (lo2 & LI_D0_CBLKCNT) { d1 = (u16)(k - i); break; }
            if (lo2 > 2) k += lo2 - 2;
        }
        if (!d1) d1 = 1;
        out->delta[1] = d1;
        return 0;
    }

    /* HEAD / PLAIN：按内核 z_erofs_load_compact_lcluster 的倒推法算 pblk */
    out->clusterofs = (u16)lo;
    u32 nblk = 0;
    {
        int ii = (int)i;
        int big = (z->advise & 0x2) ? 1 : 0;   /* BIG_PCLUSTER_1 */
        while (ii > 0) {
            ii--;
            unsigned bp = encodebits * (unsigned)ii;
            u64 tmp = 0;
            for (int q = 0; q < 5; q++) tmp |= (u64)pack[bp / 8 + q] << (8 * q);
            unsigned val = (u32)((tmp >> (bp & 7)) & ((1u << encodebits) - 1));
            unsigned lj = val & ((1u << lobits) - 1);
            int tj = (int)((val >> lobits) & 3);
            if (tj == T_NONHEAD) {
                if (lj & LI_D0_CBLKCNT) {
                    if (!big) return -1;
                    ii--;
                    nblk += lj & ~LI_D0_CBLKCNT;
                    continue;
                }
                if (big) {
                    if (lj <= 1) return -1;
                    ii -= (int)lj - 2;
                } else {
                    ii -= (int)lj;
                }
                continue;
            }
            nblk++;
        }
    }
    out->pblk = blkbase + nblk;
    return 0;
}

static int decode_full(const struct zinfo *z, u64 lcn, struct lcn *out)
{
    memset(out, 0, sizeof(*out));
    u64 pos = z->ebase + lcn * 8;
    u8 e[8];
    if (pread_exact(g_fd, e, 8, pos)) return -1;
    u16 advise = rd16(e);
    int type = advise & 3;
    out->type = type;
    out->partial = !!(advise & LI_PARTIAL_REF);
    if (type == T_NONHEAD) {
        out->clusterofs = (u16)(1u << z->lcbits);
        u16 d0 = rd16(e + 2);
        if (d0 & LI_D0_CBLKCNT) { out->compressedblks = d0 & ~LI_D0_CBLKCNT; out->delta[0] = 1; }
        else out->delta[0] = d0;
        out->delta[1] = rd16(e + 4);
    } else {
        out->clusterofs = rd16(e + 2);
        out->pblk = rd32(e + 4);
    }
    return 0;
}

static int z_decode(const struct zinfo *z, u64 lcn, struct lcn *out)
{
    if (z->in->layout == L_COMPRESSED_COMPACT) return decode_compact(z, lcn, out);
    return decode_full(z, lcn, out);
}

/* 一个 extent 的压缩块数，语义同 z_erofs_get_extent_compressedlen */
static u32 extent_cblks(const struct zinfo *z, u64 lcn, const struct lcn *e)
{
    int big1 = z->advise & ADV_BIG_PCLUSTER_1;
    int big2 = z->advise & ADV_BIG_PCLUSTER_2;
    if ((e->type == T_HEAD1 && !big1) ||
        ((e->type == T_PLAIN || e->type == T_HEAD2) && !big2) ||
        ((lcn + 1) * z->lcsize >= z->in->size))
        return 1;
    if (e->compressedblks) return e->compressedblks;
    struct lcn d;
    if (z_decode(z, lcn + 1, &d)) return 1;
    if (d.type == T_NONHEAD && d.compressedblks) return d.compressedblks;
    return 1;
}

/* 把压缩文件按 extent 解开写进 out_fd（用 pwrite，允许乱序重叠） */
static int com_extract(struct einode *in, int out_fd)
{
    struct zinfo z;
    int rc = zinfo_load(in, &z);
    if (rc) return rc;
    if (in->size > (u64)256 << 20) return -1;

    u8 *out = calloc((size_t)in->size + 1, 1);
    if (!out) return -1;
    int window_used = 0;

    for (u64 lcn = 0; lcn < z.totalidx; lcn++) {
        struct lcn e;
        if (z_decode(&z, lcn, &e)) { free(out); return -1; }
        if (e.type == T_NONHEAD) continue;
        u64 la = (lcn << z.lcbits) + e.clusterofs;
        if (la >= in->size) continue;

        u64 end = (lcn + 1) << z.lcbits;
        if (end > in->size) end = in->size;
        for (u64 j = lcn + 1; j < z.totalidx; j++) {
            struct lcn d;
            if (z_decode(&z, j, &d)) break;
            if (d.type != T_NONHEAD) {
                end = (j << z.lcbits) + d.clusterofs;
                if (end > in->size) end = in->size;
                break;
            }
        }
        u64 llen = end > la ? end - la : 0;
        if (!llen) continue;

        if (e.type == T_PLAIN) {
            if (pread_exact(g_fd, out + la, (size_t)llen, (u64)e.pblk * g_bs)) { free(out); return -1; }
            continue;
        }

        u64 data_off, data_len;
        int tail_inline = (z.advise & ADV_INLINE_PCLUSTER) && z.idata_size && end >= in->size;
        if (tail_inline) {
            u64 area_end = z.ebase + z.totalidx * 8;
            if (in->layout == L_COMPRESSED_COMPACT) {
                u64 c2b = compacted_2b_count(&z);
                unsigned c4i = compacted_initial(&z);
                area_end = z.ebase + (u64)c4i * 4 + c2b * 2 +
                           ((z.totalidx > c4i + c2b) ? ((z.totalidx - c4i - c2b + 15) / 16) * 32 : 0);
            }
            data_off = area_end;
            data_len = z.idata_size;
        } else {
            data_off = (u64)e.pblk * g_bs;
            data_len = (u64)extent_cblks(&z, lcn, &e) * g_bs;
        }
        if (data_len > (u64)8 << 20) data_len = (u64)8 << 20;
        u8 *src = malloc((size_t)data_len);
        if (!src) { free(out); return -1; }
        if (pread_exact(g_fd, src, (size_t)data_len, data_off)) { free(src); free(out); return -1; }

        /* 内核 z_erofs_fixup_insize：pcluster 首部可能有零填充，跳过 */
        size_t skip = 0;
        while (skip < (size_t)data_len && src[skip] == 0) skip++;
        if (skip == (size_t)data_len) { free(src); free(out); return 2; }
        const u8 *cin = src + skip;
        size_t cinlen = (size_t)data_len - skip;

        size_t got = 0;
        int bad = lz4_decode(cin, cinlen, out + la, (size_t)llen, &got);
        if (bad || got != llen) {
            /* 独立流解不通：按「接着前面已解出的内容」再试（partial-ref） */
            size_t got2 = 0;
            int bad2 = lz4_decode_win(cin, cinlen, out, (size_t)la, (size_t)llen, &got2);
            if (getenv("EROFS_DEBUG"))
                fprintf(stderr, "  [pc] nid=%u lcn=%llu llen=%llu pblk=%u->%llu 独立=%s(%zu) 接续=%s(%zu)\n",
                        in->nid, (unsigned long long)lcn, (unsigned long long)llen,
                        e.pblk, (unsigned long long)data_off / g_bs,
                        bad ? "fail" : "ok", got, bad2 ? "fail" : "ok", got2);
            if (bad2 || got2 != llen) {
                /* 还不够：把后一个 pcluster 的压缩数据接上再解（流跨 pcluster 继续） */
                struct lcn en;
                int ok3 = 0;
                if (lcn + 1 < z.totalidx && !z_decode(&z, lcn + 1, &en) && en.type != T_NONHEAD) {
                    u64 nb2 = (u64)extent_cblks(&z, lcn + 1, &en);
                    if (!nb2) nb2 = 1;
                    u64 len2 = nb2 * g_bs;
                    if (len2 <= (u64)8 << 20) {
                        u8 *s2 = malloc((size_t)(data_len + len2));
                        if (s2 && !pread_exact(g_fd, s2, (size_t)data_len, data_off) &&
                            !pread_exact(g_fd, s2 + data_len, (size_t)len2, (u64)en.pblk * g_bs)) {
                            size_t got3 = 0;
                            int bad3 = lz4_decode_win(s2, (size_t)(data_len + len2), out, (size_t)la, (size_t)llen, &got3);
                            if (!bad3 && got3 == llen) ok3 = 1;
                        }
                        free(s2);
                    }
                }
                /* 还没够：块数可能被低估，逐块加着试 */
                if (!ok3) {
                    for (int k = 1; k <= 32 && !ok3; k++) {
                        u64 dl = data_len + (u64)k * g_bs;
                        if (dl > (u64)8 << 20) break;
                        u8 *s3 = malloc((size_t)dl);
                        if (!s3) break;
                        if (!pread_exact(g_fd, s3, (size_t)dl, data_off)) {
                            size_t got4 = 0;
                            int bad4 = lz4_decode_win(s3, (size_t)dl, out, (size_t)la, (size_t)llen, &got4);
                            if (!bad4 && got4 == llen) ok3 = 1;
                        }
                        free(s3);
                    }
                }
                if (!ok3) { free(src); free(out); return 2; }
            }
            window_used = 1;
        }
        free(src);
    }

    if (getenv("EROFS_DEBUG") && window_used)
        fprintf(stderr, "  [pc] nid=%u 用到接续窗口\n", in->nid);
    ssize_t w = pwrite(out_fd, out, (size_t)in->size, 0);
    free(out);
    return w == (ssize_t)in->size ? 0 : -1;
}

/* 整文件单流：把该 inode 所有 pcluster 的压缩数据按顺序拼成一段输入，
 * 一次解压到 size 字节。用于跨 pcluster 共享窗口（partial-ref）的文件。 */
static int com_stream(struct einode *in, int out_fd)
{
    struct zinfo z;
    if (zinfo_load(in, &z)) return -1;
    if (z.advise & ADV_INLINE_PCLUSTER) return -1;   /* 行内尾巴另走原路径 */
    if (getenv("EROFS_DEBUG")) fprintf(stderr, "  [stream] 进入 nid=%u advise=0x%x\n", in->nid, z.advise);

    u64 total_in = 0;
    int ext = 0, npl = 0;
    u64 plain_lo = ~(u64)0;
    struct { u64 la, len; u32 pblk; } pl[16];
    struct { u64 off, len; } *ex = calloc((size_t)z.totalidx + 1, sizeof(*ex));
    if (!ex) return -1;
    for (u64 lcn = 0; lcn < z.totalidx; lcn++) {
        struct lcn e;
        if (z_decode(&z, lcn, &e)) { free(ex); return -1; }
        if (e.type != T_HEAD1 && e.type != T_HEAD2 && e.type != T_PLAIN) continue;
        if (e.type == T_PLAIN) {
            /* 尾部未压缩簇：单独记录，解完压缩流后原样落盘 */
            u64 la = (lcn << z.lcbits) + e.clusterofs;
            u64 end = (lcn + 1) << z.lcbits;
            if (end > in->size) end = in->size;
            for (u64 k = lcn + 1; k < z.totalidx; k++) {
                struct lcn d;
                if (z_decode(&z, k, &d)) break;
                if (d.type != T_NONHEAD) { end = (k << z.lcbits) + d.clusterofs; break; }
            }
            if (end > in->size) end = in->size;
            if (npl < 16 && end > la) {
                pl[npl].la = la; pl[npl].len = end - la; pl[npl].pblk = e.pblk; npl++;
                if (la < plain_lo) plain_lo = la;
            }
            continue;
        }
        u64 nb = (u64)extent_cblks(&z, lcn, &e);
        if (!nb) nb = 1;
        ex[ext].off = (u64)e.pblk * g_bs;
        ex[ext].len = nb * g_bs;
        total_in += ex[ext].len;
        ext++;
    }
    if (getenv("EROFS_DEBUG"))
        fprintf(stderr, "  [stream-prep] nid=%u ext=%d in=%llu size=%llu\n",
                in->nid, ext, (unsigned long long)total_in, (unsigned long long)in->size);
    if (!ext || total_in > (u64)48 << 20 || in->size > (u64)256 << 20) { free(ex); return -1; }
    u8 *src = malloc((size_t)total_in);
    u8 *dst = malloc((size_t)in->size);
    if (!src || !dst) { free(src); free(dst); free(ex); return -1; }
    u64 at = 0;
    for (int i = 0; i < ext; i++) {
        u8 *tmp = malloc((size_t)ex[i].len);
        if (!tmp || pread_exact(g_fd, tmp, (size_t)ex[i].len, ex[i].off)) { free(tmp); free(src); free(dst); free(ex); return -1; }
        /* 每个 pcluster 首部的零填充要跳过（内核 z_erofs_fixup_insize） */
        size_t sk = 0;
        while (sk < (size_t)ex[i].len && tmp[sk] == 0) sk++;
        memcpy(src + at, tmp + sk, (size_t)ex[i].len - sk);
        at += (u64)ex[i].len - sk;
        free(tmp);
    }
    free(ex);
    if (getenv("EROFS_DEBUG")) fprintf(stderr, "  [stream] 读入完成 at=%llu npl=%d plain_lo=%llu\n",
        (unsigned long long)at, npl, (unsigned long long)plain_lo);
    u64 want = (npl && plain_lo != ~(u64)0) ? plain_lo : in->size;
    if (want > in->size) want = in->size;
    size_t got = 0;
    int bad = lz4_decode(src, (size_t)at, dst, (size_t)want, &got);
    if (getenv("EROFS_DEBUG"))
        fprintf(stderr, "  [stream] nid=%u ext=%d in=%llu want=%llu got=%zu bad=%d\n",
                in->nid, ext, (unsigned long long)total_in,
                (unsigned long long)in->size, got, bad);
    if (bad || got != want) {
        free(src); free(dst);
        return -1;
    }
    ssize_t w = pwrite(out_fd, dst, (size_t)got, 0);
    free(src);
    if (w != (ssize_t)got) { free(dst); return -1; }
    /* 尾部 PLAIN 直接原样写 */
    for (int i = 0; i < npl; i++) {
        u8 *raw = malloc((size_t)pl[i].len);
        if (!raw || pread_exact(g_fd, raw, (size_t)pl[i].len, (u64)pl[i].pblk * g_bs)) { free(raw); free(dst); return -1; }
        ssize_t w2 = pwrite(out_fd, raw, (size_t)pl[i].len, (off_t)pl[i].la);
        free(raw);
        if (w2 != (ssize_t)pl[i].len) { free(dst); return -1; }
    }
    free(dst);
    return 0;
}

/* 先按 pcluster 独立解，碰到 partial-ref（返回 2）再整文件单流兜底 */
static int com_extract_auto(struct einode *in, int out_fd)
{
    int rc = com_extract(in, out_fd);
    if (rc == 2) rc = com_stream(in, out_fd);
    if (rc) return -1;
    return 0;
}

/* ---------------- 目录 ---------------- */
struct dent { char name[256]; u32 nid; u8 type; };

static int read_flat(struct einode *in, u8 **buf, u64 *len);

static int dir_collect(struct einode *d, struct dent **ents, int *count)
{
    u8 *data = NULL; u64 size = 0;
    if (read_flat(d, &data, &size)) {
        /* 压缩目录：解到临时文件再读进来 */
        int tmp = open(tmp_path(".erofs_dir"), O_RDWR | O_CREAT | O_TRUNC, 0600);
        if (tmp < 0) return -1;
        if (com_extract_auto(d, tmp)) { close(tmp); unlink(tmp_path(".erofs_dir")); return -1; }
        data = malloc((size_t)d->size + 1);
        if (!data) { close(tmp); unlink(tmp_path(".erofs_dir")); return -1; }
        if (pread_exact(tmp, data, (size_t)d->size, 0)) { free(data); close(tmp); unlink(tmp_path(".erofs_dir")); return -1; }
        close(tmp); unlink(tmp_path(".erofs_dir"));
        size = d->size;
    }
    int cap = 64, n = 0;
    struct dent *out = calloc((size_t)cap, sizeof(*out));
    for (u64 base = 0; base < size; base += g_bs) {
        u64 blk_end = base + g_bs; if (blk_end > size) blk_end = size;
        u64 pos = base;
        while (pos + 12 <= blk_end) {
            const u8 *e = data + pos;
            u64 nid = rd64(e);
            u16 nameoff = rd16(e + 8);
            u8 ftype = e[10];
            if (nid == 0 || nameoff == 0 || base + nameoff >= blk_end) break;
            u64 nstart = base + nameoff, nend = blk_end;
            u64 scan = pos + 12;
            while (scan + 12 <= blk_end) {
                u16 no2 = rd16(data + scan + 8);
                if (no2 > nameoff) { nend = base + no2; break; }
                scan += 12;
            }
            u64 nl = nend - nstart; if (nl > 255) nl = 255;
            if (n >= cap) { cap *= 2; out = realloc(out, (size_t)cap * sizeof(*out)); }
            memcpy(out[n].name, data + nstart, (size_t)nl);
            out[n].name[nl] = 0;
            out[n].nid = (u32)nid;
            out[n].type = ftype;
            n++;
            pos += 12;
        }
    }
    free(data);
    *ents = out; *count = n;
    return 0;
}

static int read_flat(struct einode *in, u8 **buf, u64 *len)
{
    if (in->layout != L_FLAT_PLAIN && in->layout != L_FLAT_INLINE) return -1;
    if (in->size > (u64)64 << 20) return -1;
    u8 *b = malloc((size_t)in->size + 1);
    if (!b) return -1;
    u64 done = 0, cap = 0;
    if (in->layout == L_FLAT_INLINE) {
        cap = inline_cap(in);
        if (cap > in->size) cap = in->size;
        if (cap && pread_exact(g_fd, b, (size_t)cap, inline_off(in))) { free(b); return -1; }
        done = cap;
    }
    while (done < in->size) {
        u64 chunk = g_bs; if (in->size - done < chunk) chunk = in->size - done;
        if (pread_exact(g_fd, b + done, (size_t)chunk, (u64)in->blkaddr * g_bs + done)) { free(b); return -1; }
        done += chunk;
    }
    b[in->size] = 0;
    *buf = b; *len = in->size;
    return 0;
}

static int lookup(const char *path, struct einode *out)
{
    u32 nid = g_root_nid;
    char tmp[1024];
    snprintf(tmp, sizeof(tmp), "%s", path);
    char *save = NULL;
    for (char *p = strtok_r(tmp, "/", &save); p; p = strtok_r(NULL, "/", &save)) {
        struct einode d;
        if (inode_load(nid, &d)) return -1;
        struct dent *ents = NULL; int n = 0;
        if (dir_collect(&d, &ents, &n)) return -1;
        int found = 0;
        for (int i = 0; i < n; i++) if (!strcmp(ents[i].name, p)) { nid = ents[i].nid; found = 1; break; }
        free(ents);
        if (!found) return -1;
    }
    return inode_load(nid, out);
}

static int mkdirs(const char *p)
{
    char tmp[1024]; snprintf(tmp, sizeof(tmp), "%s", p);
    for (char *q = tmp + 1; *q; q++) if (*q == '/') { *q = 0; mkdir(tmp, 0755); *q = '/'; }
    mkdir(tmp, 0755);
    return 0;
}

static int g_keep_mode, g_ok, g_fail;

static int extract_dir(const char *path, const char *out_dir)
{
    struct einode d;
    if (lookup(path, &d)) return -1;
    struct dent *ents = NULL; int n = 0;
    if (dir_collect(&d, &ents, &n)) return -1;
    for (int i = 0; i < n; i++) {
        if (!strcmp(ents[i].name, ".") || !strcmp(ents[i].name, "..")) continue;
        char sub[1024], dst[1024];
        snprintf(sub, sizeof(sub), "%s/%s", path, ents[i].name);
        snprintf(dst, sizeof(dst), "%s/%s", out_dir, ents[i].name);
        struct einode in;
        if (inode_load(ents[i].nid, &in)) continue;
        int t = in.mode & 0170000;
        if (t == 0040000) {
            mkdirs(dst);
            extract_dir(sub, dst);
        } else if (t == 0120000) {
            u8 *b = NULL; u64 len = 0;
            if (read_flat(&in, &b, &len)) {
                if (getenv("EROFS_DEBUG"))
                    fprintf(stderr, "  [fail-link] %s nid=%u layout=%d\n", sub, in.nid, in.layout);
                g_fail++; continue;
            }
            unlink(dst);
            if (!symlink((char *)b, dst)) g_ok++;
            free(b);
        } else if (t == 0100000) {
            int fd = open(dst, O_WRONLY | O_CREAT | O_TRUNC, 0644);
            if (fd < 0) { g_fail++; continue; }
            int rc;
            if (in.layout == L_FLAT_PLAIN || in.layout == L_FLAT_INLINE) {
                u64 done = 0, cap = 0;
                u8 *buf = malloc(g_bs);
                rc = 0;
                if (in.layout == L_FLAT_INLINE) {
                    cap = inline_cap(&in);
                    if (cap > in.size) cap = in.size;
                    if (cap) {
                        if (pread_exact(g_fd, buf, (size_t)cap, inline_off(&in))) rc = -1;
                        else if (write(fd, buf, (size_t)cap) != (ssize_t)cap) rc = -1;
                        done = cap;
                    }
                }
                while (!rc && done < in.size) {
                    u64 chunk = g_bs; if (in.size - done < chunk) chunk = in.size - done;
                    if (pread_exact(g_fd, buf, (size_t)chunk, (u64)in.blkaddr * g_bs + done)) { rc = -1; break; }
                    if (write(fd, buf, (size_t)chunk) != (ssize_t)chunk) { rc = -1; break; }
                    done += chunk;
                }
                free(buf);
            } else {
                rc = com_extract_auto(&in, fd);
            }
            close(fd);
            if (rc) {
                if (getenv("EROFS_DEBUG"))
                    fprintf(stderr, "  [fail] %s nid=%u size=%llu layout=%d blkaddr=%u\n",
                            sub, in.nid, (unsigned long long)in.size, in.layout, in.blkaddr);
                unlink(dst); g_fail++; continue;
            }
            if (g_keep_mode) chmod(dst, in.mode & 07777);
            g_ok++;
        }
    }
    free(ents);
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "用法：erofs info|ls|extract|cat <img> [路径]\n");
        return 2;
    }
    const char *cmd = argv[1], *img = argv[2];
    g_fd = open(img, O_RDONLY);
    if (g_fd < 0) { perror(img); return 2; }

    u8 sb[128];
    if (pread_exact(g_fd, sb, 128, 1024) || rd32(sb) != 0xE0F5E1E2) {
        fprintf(stderr, "不是 EROFS 镜像\n");
        return 2;
    }
    g_bs = 1u << sb[12];
    g_root_nid = rd16(sb + 14);
    g_inos = (u32)rd64(sb + 16);
    u32 blocks = rd32(sb + 0x24);
    g_meta_blk = rd32(sb + 0x28);
    u32 xattr_blk = rd32(sb + 0x2c);
    u32 incompat = rd32(sb + 0x50);
    char vol[17] = {0}; memcpy(vol, sb + 0x40, 16);

    if (!strcmp(cmd, "info")) {
        printf("文件系统：EROFS（只读）\n");
        printf("卷标    ：%s\n", vol[0] ? vol : "(无)");
        printf("块大小  ：%u\n", g_bs);
        printf("总块数  ：%u（%.1f MB）\n", blocks, blocks * (double)g_bs / 1048576.0);
        printf("inode   ：%u 个，根 nid %u，meta 块 %u，共享 xattr 块 %u\n", g_inos, g_root_nid, g_meta_blk, xattr_blk);
        printf("特性    ：incompat=0x%x compat=0x%x\n", incompat, rd32(sb + 8));
        return 0;
    }

    if (!strcmp(cmd, "ls")) {
        const char *path = argc > 3 ? argv[3] : "/";
        struct einode d;
        if (lookup(path, &d)) { fprintf(stderr, "找不到 %s\n", path); return 1; }
        struct dent *ents = NULL; int n = 0;
        if (dir_collect(&d, &ents, &n)) { fprintf(stderr, "读目录失败\n"); return 1; }
        int shown = 0;
        for (int i = 0; i < n; i++) {
            if (!strcmp(ents[i].name, ".") || !strcmp(ents[i].name, "..")) continue;
            struct einode in;
            char kind = '?'; long long sz = -1;
            if (!inode_load(ents[i].nid, &in)) {
                int t = in.mode & 0170000;
                kind = t == 0040000 ? 'd' : t == 0120000 ? 'l' : t == 0100000 ? '-' : '?';
                sz = (long long)in.size;
            }
            printf("%c %10lld  %s\n", kind, sz, ents[i].name);
            shown++;
        }
        printf("共 %d 项\n", shown);
        return 0;
    }

    if (!strcmp(cmd, "stat")) {
        struct einode in;
        if (argc < 4) return 2;
        if (lookup(argv[3], &in)) { fprintf(stderr, "找不到\n"); return 1; }
        printf("nid %u  mode %o  size %llu  layout %d  blkaddr %u  iloc %llu  isz %d  xtail %u\n",
               in.nid, in.mode, (unsigned long long)in.size, in.layout, in.blkaddr,
               (unsigned long long)in.off, in.isz, in.xtail);
        if (in.layout == L_COMPRESSED_COMPACT || in.layout == L_COMPRESSED_FULL) {
            struct zinfo z;
            int rc = zinfo_load(&in, &z);
            printf("  压缩：advise=0x%x alg=%u/%u lcbits=%u totalidx=%llu ebase=%llu idata=%u rc=%d\n",
                   z.advise, z.alg[0], z.alg[1], z.lcbits,
                   (unsigned long long)z.totalidx, (unsigned long long)z.ebase, z.idata_size, rc);
            for (u64 i = 0; i < z.totalidx && i < 16; i++) {
                struct lcn e;
                if (z_decode(&z, i, &e)) break;
                printf("  lcn %llu: type %d cofs %u pblk %u cblks %u delta %u/%u\n",
                       (unsigned long long)i, e.type, e.clusterofs, e.pblk, e.compressedblks,
                       e.delta[0], e.delta[1]);
            }
        }
        return 0;
    }

    if (!strcmp(cmd, "cat")) {
        if (argc < 4) { fprintf(stderr, "要给出文件路径\n"); return 2; }
        struct einode in;
        if (lookup(argv[3], &in)) { fprintf(stderr, "找不到 %s\n", argv[3]); return 1; }
        if ((in.mode & 0170000) != 0100000) { fprintf(stderr, "不是普通文件\n"); return 1; }
        if (in.layout == L_FLAT_PLAIN || in.layout == L_FLAT_INLINE) {
            u8 *b = NULL; u64 len = 0;
            if (read_flat(&in, &b, &len)) return 1;
            fwrite(b, 1, (size_t)len, stdout);
            free(b);
            return 0;
        }
        /* 压缩文件：先落临时文件再输出 */
        int tmp = open(tmp_path(".erofs_cat"), O_RDWR | O_CREAT | O_TRUNC, 0600);
        if (tmp < 0) return 1;
        if (com_extract_auto(&in, tmp)) { close(tmp); unlink(tmp_path(".erofs_cat")); return 1; }
        lseek(tmp, 0, SEEK_SET);
        char buf[65536];
        ssize_t r;
        while ((r = read(tmp, buf, sizeof(buf))) > 0) fwrite(buf, 1, (size_t)r, stdout);
        close(tmp); unlink(tmp_path(".erofs_cat"));
        return 0;
    }

    if (!strcmp(cmd, "extract")) {
        if (argc < 4) { fprintf(stderr, "用法：erofs extract <img> <out>\n"); return 2; }
        const char *out = argv[3];
        const char *sub = "";
        for (int i = 4; i < argc; i++) {
            if (!strcmp(argv[i], "--keep-mode")) g_keep_mode = 1;
            else if (!strcmp(argv[i], "--path") && i + 1 < argc) sub = argv[++i];
        }
        mkdirs(out);
        extract_dir(sub, out);
        printf("解出 %d 个文件/链接，失败 %d\n", g_ok, g_fail);
        return g_fail ? 3 : 0;
    }
    fprintf(stderr, "未知命令 %s\n", cmd);
    return 2;
}