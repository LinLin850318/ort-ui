/* SPDX-License-Identifier: GPL-3.0-or-later */

/*
 * Venus —— 用户态整机虚拟引擎的 CPU 内核：aarch64 指令级解释器 + 自管客机物理内存
 * + 一组 HLE 系统调用。
 *
 * 为什么要它：root 才有 /dev/kvm，才谈得上 virtio + UEFI/GSI 那条整机路线。
 * 没有 root 的设备只能像 AndVM / VMOS 那样，在应用进程里软件模拟一台机器。
 * 这个文件就是那台机器的 CPU 与内存，不依赖 QEMU、不依赖 root、不加载内核模块。
 *
 * 边界写清楚，免得被当成魔法：
 *  - 解释执行，不做 JIT；AArch64 整数子集 + MMU/异常/BAR 设备 + 浮点标量子集。
 *    浮点已覆盖 FMOV/FABS/FNEG/FSQRT、FADD/FSUB/FMUL/FDIV/FMAX/FMIN、
 *    FMADD 家族、FCMP、FP↔通用寄存器、SCVTF/UCVTF/FCVTZS/FCVTZU、FP 的 LDR/STR，
 *    编译器生成的 float/double C 代码可以直接跑（native/venus/test_fp.c）。
 *    向量/SIMD（Q 寄存器打包、LD1/ST1、movi v*.16b）还没做，是下一步。
 *  - 内存是一块 64 MB 客机物理内存，越界即 fault，不做宿主内存裸奔。
 *  - svc #0 走 HLE：write / exit / brk / clock_gettime / read 由宿主代跑。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <math.h>
#include <fcntl.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include "aurora.h"
#include "a3d.h"
#include "agl.h"
#include "agsl.h"
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/ioctl.h>
#if defined(__linux__)
#include <linux/kvm.h>
#endif

typedef struct {
    unsigned char e_ident[16];
    uint16_t e_type, e_machine;
    uint32_t e_version;
    uint64_t e_entry, e_phoff, e_shoff;
    uint32_t e_flags;
    uint16_t e_ehsize, e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx;
} Elf64_Ehdr;

#define GUEST_BASE 0ull
#define GUEST_RAM  (64ull * 1024 * 1024)

typedef struct {
    uint64_t x[32];   /* x[31] 当 xzr/wzr 用，恒为 0 */
    uint64_t v[32];   /* V0-V31 的标量视图：单精度用低 32 位，双精度用低 64 位 */
    uint64_t sp;
    uint64_t pc;
    uint32_t nzcv;

    /* 系统寄存器（EL1 视角）。跑内核必须有这一层，否则连 SCTLR.M 都读不到。 */
    uint64_t sctlr, ttbr0, ttbr1, tcr, mair, vbar;
    uint64_t elr, spsr, esr, far, sp_el0, sp_el1;
    uint64_t cntp_ctl, cntp_cval;
    uint32_t gicd_ctlr, gicc_ctlr, gicc_pmr;
    uint32_t irq_enabled, irq_pending, irq_active;
    uint32_t el;         /* 0=EL0, 1=EL1 */
    uint32_t daif;
} cpu_t;

static uint8_t *g_ram;
static uint64_t g_base, g_size;
static int g_trace;

static void die(const char *m) { fprintf(stderr, "venus: %s\n", m); exit(2); }

static uint8_t *g2h(uint64_t a, uint64_t len);
static void shot_dump(void);

/* virgl-lite v2：把客机物理地址映射成宿主指针给 Aurora3D 直接读顶点/索引/纹理 */
static const void *venus_map(void *user, uint64_t addr, uint64_t len)
{
    (void)user;
    return g2h(addr, len);
}

static cpu_t *g_cpu;        /* ld/st 需要 MMU 状态，单独留一个指针 */
static jmp_buf g_fault;     /* 翻译失败直接跳回主循环，投递 data abort */

/* 物理读：页表遍历专用，绕过 MMU 和 MMIO。 */
static uint64_t phys_ld(uint64_t pa)
{
    uint8_t *p = g2h(pa, 8);
    uint64_t v = 0;
    if (!p) return 0;       /* 页表指向不存在的内存 = 无效描述符 */
    memcpy(&v, p, 8);
    return v;
}

static int mmu_on(void) { return g_cpu && (g_cpu->sctlr & 1); }

/* 4KB 粒度、L0..L3 页表遍历；返回 0 表示无效描述符。 */
static uint64_t mmu_walk(uint64_t va)
{
    int t0sz = (int)(g_cpu->tcr & 0x3f);
    if (t0sz >= 63) return 0;
    int use_ttbr1 = va >= (1ull << (64 - t0sz));
    int tsz = use_ttbr1 ? (int)((g_cpu->tcr >> 16) & 0x3f) : t0sz;
    if (tsz >= 63) return 0;

    /* VA 有效位宽决定每级索引宽度：顶层可能不足 9 位（如 39-bit 内核空间）。 */
    int va_bits = 64 - tsz;
    uint64_t tbl = (use_ttbr1 ? g_cpu->ttbr1 : g_cpu->ttbr0) & ~0xfffull;

    for (int lvl = 0; lvl <= 3; lvl++) {
        int shift = 12 + 9 * (3 - lvl);
        int bits = va_bits - shift;
        if (bits <= 0) continue;             /* 该级在 VA 位宽之外，直接跳过 */
        if (bits > 9) bits = 9;
        uint64_t idx = (va >> shift) & ((1ull << bits) - 1);
        uint64_t d = phys_ld(tbl + idx * 8);
        if (!(d & 1)) return 0;
        if (lvl == 3) {
            if ((d & 3) != 3) return 0;      /* 末级必须是 page 描述符 */
            return (d & 0x0000fffffffff000ull) | (va & 0xfffull);
        }
        if ((d & 3) == 1) {                  /* block 描述符：PA 在 descriptor 的 [47:shift] */
            uint64_t mask = (1ull << shift) - 1;
            return (d & ~mask & 0x0000fffffffffull) | (va & mask);
        }
        if ((d & 3) != 3) return 0;          /* 保留编码 */
        tbl = d & 0x0000fffffffff000ull;
    }
    return 0;
}

#define GICD_PHYS 0x08000000ull
#define GICC_PHYS 0x08010000ull
#define TIMER_IRQ 30

#define VIRTIO_PHYS 0x0A000000ull
#define VIRTIO_STRIDE 0x200
#define VIRTIO_NDEV 5
#define VIRTIO_ID_NET 1
#define VIRTIO_ID_BLK 2
#define VIRTIO_ID_CONSOLE 3
#define VIRTIO_ID_GPU 16

#define UART_PHYS 0x09000000ull
#define UART_SPAN 0x1000ull

/* 下面 virtio 代码要用到客机内存读写，先声明（定义在后面）。 */
static uint64_t ld(uint64_t va, unsigned sz);
static void st(uint64_t va, uint64_t v, unsigned sz);
static uint32_t g_cur_insn;

/* ---- virtio-mmio（version 2，split virtqueue） ---- */
typedef struct {
    uint32_t dev_id;
    uint32_t status;
    uint32_t isr;
    uint32_t qsel;
    uint32_t qnum;
    uint32_t qready;
    uint64_t desc, avail, used;
    uint32_t used_idx;
    uint64_t written;      /* 已投递的字节/包计数，便于自检 */
} vdev_t;

static vdev_t g_vdev[VIRTIO_NDEV];

/* ---- Aurora 图形：virtio-gpu 控制队列 → 软件合成 → RFB ---- */
#define GPU_MAX_RES 8
typedef struct {
    uint32_t id, w, h, format;
    uint64_t base;          /* 客机 backing 内存起始物理地址 */
    int used;
} gpu_res_t;

static gpu_res_t g_res[GPU_MAX_RES];
static asurf *g_fb;             /* 扫描输出的合成目标 */
static vnc_server *g_vnc;
static uint32_t g_scanout_res;
static uint64_t g_gpu_frames;
static a3d_ctx *g_a3d;          /* 软件 3D 管线：和 2D 共用同一块扫描输出 */
static atex g_a3d_tex;
static agpu *g_agpu;            /* GPU 后端：EGL/GLES3，拿不到就回落到软件 */
static int g_agpu_tried;
static char g_vs_src[4096], g_fs_src[4096];
static aprog g_sw_vs, g_sw_fs;      /* GLSL 编译产物：没有 GPU 时用它 */
static int g_sw_ready;
static float g_a3d_mvp[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};

static agpu *agpu_ensure(void)
{
    if (g_agpu_tried) return g_agpu;
    g_agpu_tried = 1;
    if (getenv("AURORA_SOFT")) return NULL;
    if (!g_fb) return NULL;
    g_agpu = agpu_new(g_fb->w, g_fb->h);
    if (g_agpu && !agpu_ok(g_agpu)) {
        fprintf(stderr, "venus: gpu 后端不可用（%s），用软件光栅\n", agpu_error(g_agpu));
        agpu_free(g_agpu);
        g_agpu = NULL;
    } else if (g_agpu) {
        fprintf(stderr, "venus: 3D 走 GPU（%s）\n", agpu_renderer(g_agpu));
    }
    return g_agpu;
}

/* GPU 渲染完把帧读回扫描输出，VNC 侧不需要知道用的哪条路径。 */
static void agpu_present(void)
{
    if (!g_agpu || !g_fb) return;
    agpu_read(g_agpu, g_fb);
    vnc_dirty(g_vnc, 0, 0, g_fb->w, g_fb->h);
}

static a3d_ctx *a3d_ensure(void)
{
    if (!g_fb) return NULL;
    if (!g_a3d) {
        g_a3d = a3d_new(g_fb, g_fb->w, g_fb->h);
        if (g_a3d) a3d_clear(g_a3d, 0xff000000, 1.0f);
    }
    return g_a3d;
}

/* 帧序列落盘：VENUS_SHOTS=/tmp/shot 时，每次提交后写一张 PPM，用来做动画证据。 */
static void shot_dump(void)
{
    static const char *base;
    static int ready, idx;
    if (!ready) { base = getenv("VENUS_SHOTS"); ready = 1; }
    if (!base || !g_fb) return;
    char path[512];
    snprintf(path, sizeof(path), "%s_%03d.ppm", base, idx++);
    FILE *f = fopen(path, "wb");
    if (!f) return;
    fprintf(f, "P6\n%d %d\n255\n", g_fb->w, g_fb->h);
    for (int y = 0; y < g_fb->h; y++)
        for (int x = 0; x < g_fb->w; x++) {
            uint32_t p = g_fb->px[y * g_fb->stride + x];
            fputc((p >> 16) & 0xff, f);
            fputc((p >> 8) & 0xff, f);
            fputc(p & 0xff, f);
        }
    fclose(f);
}

/* 3D 命令直接改扫描输出，画完就把脏矩形推给 VNC。 */
static void a3d_flush(void)
{
    if (g_fb) vnc_dirty(g_vnc, 0, 0, g_fb->w, g_fb->h);
    shot_dump();
}

static gpu_res_t *res_find(uint32_t id, int create, uint32_t w, uint32_t h, uint32_t fmt)
{
    for (int i = 0; i < GPU_MAX_RES; i++)
        if (g_res[i].used && g_res[i].id == id) return &g_res[i];
    if (!create) return NULL;
    for (int i = 0; i < GPU_MAX_RES; i++) {
        if (!g_res[i].used) {
            g_res[i].used = 1;
            g_res[i].id = id;
            g_res[i].w = w; g_res[i].h = h; g_res[i].format = fmt;
            return &g_res[i];
        }
    }
    return NULL;
}

static void gpu_present(const gpu_res_t *r)
{
    if (!g_fb || !r || !r->base) return;
    int w = r->w < (uint32_t)g_fb->w ? (int)r->w : g_fb->w;
    int h = r->h < (uint32_t)g_fb->h ? (int)r->h : g_fb->h;
    for (int y = 0; y < h; y++) {
        uint8_t *src = g2h(r->base + (uint64_t)y * r->w * 4, (uint64_t)w * 4);
        if (!src) break;
        for (int x = 0; x < w; x++) {
            uint32_t b0 = src[x * 4 + 0], b1 = src[x * 4 + 1];
            uint32_t b2 = src[x * 4 + 2], b3 = src[x * 4 + 3];
            /* virtio-gpu 默认 B8G8R8A8_UNORM */
            g_fb->px[(size_t)y * g_fb->stride + x] = (b3 << 24) | (b2 << 16) | (b1 << 8) | b0;
        }
    }
    g_gpu_frames++;
    vnc_dirty(g_vnc, 0, 0, w, h);
}

/* 控制队列：把只读描述符串起来当命令，写回答进可写描述符。 */
static uint32_t gpu_ctrl(vdev_t *d)
{
    uint64_t desc = d->desc;
    uint16_t head = (uint16_t)ld(d->avail + 4 + (uint64_t)(d->used_idx % (d->qnum ? d->qnum : 1)) * 2, 2);
    uint8_t cmd[4096];
    size_t clen = 0;
    uint64_t out_addr = 0;
    uint32_t out_len = 0;

    uint16_t idx = head;
    for (int hop = 0; hop < 32; hop++) {
        uint64_t da = ld(desc + (uint64_t)idx * 16, 8);
        uint32_t dl = (uint32_t)ld(desc + (uint64_t)idx * 16 + 8, 4);
        uint16_t flags = (uint16_t)ld(desc + (uint64_t)idx * 16 + 12, 2);
        uint16_t nextd = (uint16_t)ld(desc + (uint64_t)idx * 16 + 14, 2);
        if (flags & 2) {                       /* DEVICE_WRITE：回答缓冲区 */
            out_addr = da;
            out_len = dl;
        } else if (clen + dl <= sizeof(cmd)) {
            uint8_t *p = g2h(da, dl);
            if (p) { memcpy(cmd + clen, p, dl); clen += dl; }
        }
        if (!(flags & 1)) break;
        idx = nextd;
    }
    if (clen < 24) return 0;

    uint32_t t;
    memcpy(&t, cmd, 4);
    uint32_t resp_type = 0x1100;               /* OK_NODATA */
    uint8_t resp[512];
    size_t rlen = 24;
    memcpy(resp, cmd, 24);                     /* 回显 hdr（type 换成响应类型） */
    memset(resp, 0, sizeof(resp));

    switch (t) {
    case 0x0100: {                             /* GET_DISPLAY_INFO */
        resp_type = 0x1101;
        rlen = 24 + 16 * 24;
        for (int i = 0; i < 16; i++) {
            uint8_t *e = resp + 24 + i * 24;
            if (i == 0 && g_fb) {
                memcpy(e, &(uint32_t){ 0 }, 4);
                memcpy(e + 4, &(uint32_t){ 0 }, 4);
                uint32_t w = (uint32_t)g_fb->w, h = (uint32_t)g_fb->h;
                memcpy(e + 8, &w, 4); memcpy(e + 12, &h, 4);
                uint32_t en = 1; memcpy(e + 16, &en, 4);
            }
        }
        break;
    }
    case 0x0101: {                             /* RESOURCE_CREATE_2D */
        uint32_t id, fmt, w, h;
        memcpy(&id, cmd + 24, 4);
        memcpy(&fmt, cmd + 28, 4);
        memcpy(&w, cmd + 32, 4);
        memcpy(&h, cmd + 36, 4);
        if (w > 4096 || h > 4096) { resp_type = 0x1202; break; }
        res_find(id, 1, w, h, fmt);
        break;
    }
    case 0x0102: {                             /* RESOURCE_UNREF */
        uint32_t id; memcpy(&id, cmd + 24, 4);
        gpu_res_t *r = res_find(id, 0, 0, 0, 0);
        if (r) r->used = 0;
        break;
    }
    case 0x0103: {                             /* SET_SCANOUT：r(16) 之后是 scanout_id，再 resource_id */
        uint32_t id; memcpy(&id, cmd + 44, 4);
        gpu_res_t *r = res_find(id, 0, 0, 0, 0);
        if (!r) { resp_type = 0x1202; break; }
        g_scanout_res = id;
        gpu_present(r);
        break;
    }
    case 0x0104: {                             /* RESOURCE_FLUSH：hdr + r(16) + resource_id */
        uint32_t id; memcpy(&id, cmd + 40, 4);
        gpu_res_t *r = res_find(id, 0, 0, 0, 0);
        if (r) gpu_present(r);
        break;
    }
    case 0x0105: {                             /* TRANSFER_TO_HOST_2D：offset(8) 之后是 resource_id */
        uint32_t id; memcpy(&id, cmd + 48, 4);
        gpu_res_t *r = res_find(id, 0, 0, 0, 0);
        if (!r) { resp_type = 0x1202; break; }
        if (!g_fb) break;
        gpu_present(r);
        break;
    }
    case 0x0106: {                             /* RESOURCE_ATTACH_BACKING */
        uint32_t id, n;
        memcpy(&id, cmd + 24, 4);
        memcpy(&n, cmd + 28, 4);
        gpu_res_t *r = res_find(id, 0, 0, 0, 0);
        if (!r) { resp_type = 0x1202; break; }
        if (n >= 1 && clen >= 32 + 16) {
            uint64_t addr; memcpy(&addr, cmd + 32, 8);
            r->base = addr;
        }
        break;
    }
    case 0x0107:                               /* DETACH_BACKING */
        break;
    case 0x0108: {                             /* GET_CAPSET_INFO：广告 virgl + Aurora3D */
        resp_type = 0x1102;
        rlen = 24 + 16;
        uint32_t capset = 1, ver = 1, size = 0x1000;   /* VIRGL capset */
        memcpy(resp + 24, &capset, 4);
        memcpy(resp + 28, &ver, 4);
        memcpy(resp + 32, &size, 4);
        uint32_t a3 = 0x3d;                            /* AURORA3D 私有 capset */
        memcpy(resp + 36, &a3, 4);
        break;
    }
    /* ---- Aurora3D：走同一块扫描输出，不需要 GL ---- */
    case 0x3D01: {                             /* CLEAR(color, depth) */
        uint32_t color; uint32_t depth_bits;
        memcpy(&color, cmd + 24, 4);
        memcpy(&depth_bits, cmd + 28, 4);
        float dz = (float)(int32_t)depth_bits / 2147483648.0f;
        if (agpu_ensure()) { agpu_clear(g_agpu, color, dz); agpu_present(); }
        else {
            a3d_ctx *c = a3d_ensure();
            if (c) { a3d_clear(c, color, dz); a3d_flush(); }
        }
        break;
    }
    case 0x3D02: {                             /* SET_MVP：16 个 float */
        if (clen >= 24 + 64) {
            memcpy(g_a3d_mvp, cmd + 24, 64);
            a3d_ctx *c = a3d_ensure();
            if (c) { amat4 m; memcpy(m.m, cmd + 24, 64); a3d_set_mvp(c, &m); }
        }
        break;
    }
    case 0x3D03: {                             /* SET_LIGHT(dir xyz, ambient) */
        a3d_ctx *c = a3d_ensure();
        if (c && clen >= 24 + 16) {
            float d[3], amb;
            memcpy(d, cmd + 24, 12);
            memcpy(&amb, cmd + 36, 4);
            a3d_set_light(c, d, amb, 0xffffffff);
        }
        break;
    }
    case 0x3D04: {                             /* SET_TEXTURE(guest_addr, w, h) */
        uint64_t addr; uint32_t w, h;
        memcpy(&addr, cmd + 24, 8);
        memcpy(&w, cmd + 32, 4);
        memcpy(&h, cmd + 36, 4);
        a3d_ctx *c = a3d_ensure();
        if (w > 0 && h > 0 && w <= 512 && h <= 512) {
            uint32_t *px = malloc((size_t)w * h * 4);
            if (px) {
                uint8_t *src = g2h(addr, (uint64_t)w * h * 4);
                if (src) {
                    for (uint32_t i = 0; i < w * h; i++) {
                        px[i] = 0xff000000u | ((uint32_t)src[i * 4 + 0] << 16) |
                                ((uint32_t)src[i * 4 + 1] << 8) | src[i * 4 + 2];
                    }
                    g_a3d_tex.w = (int)w;
                    g_a3d_tex.h = (int)h;
                    g_a3d_tex.px = px;
                    if (c) a3d_set_texture(c, &g_a3d_tex);
                }
            }
        }
        break;
    }
    case 0x3D05: {                             /* DRAW(顶点数, 每顶点 12 float) */
        uint32_t n;
        memcpy(&n, cmd + 24, 4);
        a3d_ctx *c = a3d_ensure();
        size_t need = 28 + (size_t)n * 48;
        if (agpu_ensure() && n >= 3 && n <= 60 && clen >= need) {
            a3d_vertex *v = calloc(n, sizeof(a3d_vertex));
            if (v) {
                const float *f = (const float *)(cmd + 28);
                for (uint32_t i = 0; i < n; i++) {
                    const float *b = f + i * 12;
                    v[i].pos[0] = b[0]; v[i].pos[1] = b[1]; v[i].pos[2] = b[2]; v[i].pos[3] = 1.0f;
                    v[i].nrm[0] = b[3]; v[i].nrm[1] = b[4]; v[i].nrm[2] = b[5];
                    v[i].uv[0] = b[6]; v[i].uv[1] = b[7];
                    v[i].col[0] = b[8]; v[i].col[1] = b[9]; v[i].col[2] = b[10]; v[i].col[3] = b[11];
                }
                agpu_draw(g_agpu, g_a3d_mvp, v, (int)n, &g_a3d_tex,
                          g_vs_src[0] ? g_vs_src : NULL, g_fs_src[0] ? g_fs_src : NULL);
                free(v);
                agpu_present();
                shot_dump();
            }
            break;
        }
        if (c && n >= 3 && n <= 60 && clen >= need) {
            if (g_sw_ready) a3d_set_programs(c, &g_sw_vs, &g_sw_fs);
            a3d_vertex *v = calloc(n, sizeof(a3d_vertex));
            if (v) {
                const float *f = (const float *)(cmd + 28);
                for (uint32_t i = 0; i < n; i++) {
                    const float *b = f + i * 12;
                    v[i].pos[0] = b[0]; v[i].pos[1] = b[1]; v[i].pos[2] = b[2]; v[i].pos[3] = 1.0f;
                    v[i].nrm[0] = b[3]; v[i].nrm[1] = b[4]; v[i].nrm[2] = b[5];
                    v[i].uv[0] = b[6]; v[i].uv[1] = b[7];
                    v[i].col[0] = b[8]; v[i].col[1] = b[9]; v[i].col[2] = b[10]; v[i].col[3] = b[11];
                }
                a3d_draw_triangles(c, v, (int)n);
                free(v);
                a3d_flush();
            }
        }
        break;
    }
    case 0x3D07: {                             /* SET_SHADERS(vs_addr, vs_len, fs_addr, fs_len) */
        uint64_t va, fa; uint32_t vl, fl;
        memcpy(&va, cmd + 24, 8);
        memcpy(&vl, cmd + 32, 4);
        memcpy(&fa, cmd + 36, 8);
        memcpy(&fl, cmd + 44, 4);
        if (vl > 0 && vl < sizeof(g_vs_src)) {
            uint8_t *p = g2h(va, vl);
            if (p) { size_t k = vl < sizeof(g_vs_src) - 1 ? vl : sizeof(g_vs_src) - 1; memcpy(g_vs_src, p, k); g_vs_src[k] = 0; }
        }
        if (fl > 0 && fl < sizeof(g_fs_src)) {
            uint8_t *p = g2h(fa, fl);
            if (p) { size_t k = fl < sizeof(g_fs_src) - 1 ? fl : sizeof(g_fs_src) - 1; memcpy(g_fs_src, p, k); g_fs_src[k] = 0; }
        }
        /* 同一份 GLSL 也编成 ISA 给软件路径；两边语义一致，没 GPU 的设备不会掉画面。 */
        if (g_vs_src[0] && g_fs_src[0]) {
            aprog vs, fs;
            int ok = agsl_compile(g_vs_src, 0, &vs) == 0 && agsl_compile(g_fs_src, 1, &fs) == 0;
            if (ok) {
                g_sw_vs = vs;
                g_sw_fs = fs;
                g_sw_ready = 1;
            } else {
                fprintf(stderr, "venus: GLSL 编译失败，继续用内置着色器（%s / %s）\n",
                        vs.error, fs.error);
                g_sw_ready = 0;
            }
        }
        break;
    }
    case 0x3D06: {                             /* VIRGL_SUBMIT：virgl-lite v2 命令流 */
        a3d_ctx *c = a3d_ensure();
        if (c && clen > 24) {
            int miss = 0, done = a3d_virgl_exec2(c, (const uint32_t *)(cmd + 24),
                                                 (int)((clen - 24) / 4), venus_map, NULL, &miss);
            (void)done;
            a3d_flush();
        }
        break;
    }
    default:
        resp_type = 0x1202;                    /* ERR_INVALID_PARAM */
        break;
    }

    memcpy(resp, &(uint32_t){ resp_type }, 4);
    uint64_t fence = 0;
    memcpy(&fence, cmd + 8, 8);
    memcpy(resp + 8, &fence, 8);
    if (out_addr && out_len) {
        uint8_t *o = g2h(out_addr, out_len < rlen ? out_len : rlen);
        if (o) memcpy(o, resp, out_len < rlen ? out_len : rlen);
    }
    return (uint32_t)rlen;
}
static int g_disk_fd = -1;
static uint64_t g_virtio_base = VIRTIO_PHYS;

static void virtio_reset(vdev_t *d)
{
    uint32_t id = d->dev_id;
    memset(d, 0, sizeof(*d));
    d->dev_id = id;
    d->qnum = 0;
}

static uint64_t vdev_read(vdev_t *d, uint64_t off)
{
    switch (off) {
    case 0x000: return 0x74726976ull;                  /* "virt" */
    case 0x004: return 2;                              /* version 2 */
    case 0x008: return d->dev_id;
    case 0x00c: return 0x4F525455ull;                  /* vendor "ORTU" */
    case 0x010: return d->dev_id == VIRTIO_ID_BLK ? 0x1ull : 0x1ull;
    case 0x014: return 0;
    case 0x030: return d->qsel;
    case 0x034: return 256 - 1;                        /* QueueNumMax */
    case 0x038: return d->qnum;
    case 0x044: return d->qready;
    case 0x060: return d->isr;
    case 0x070: return d->status;
    case 0x080: return d->desc;
    case 0x090: return d->avail;
    case 0x0a0: return d->used;
    case 0x0fc: return 1;
    default:
        if (off >= 0x100) return 0;                    /* config space 全零 */
        return 0;
    }
}

/* 处理一个可用环元素 */
static void virtio_handle(vdev_t *d)
{
    if (!d->qready || !d->desc || !d->avail || !d->used) return;
    uint16_t avail_idx = (uint16_t)ld(d->avail + 2, 2);
    if (avail_idx == (uint16_t)d->used_idx) return;

    uint16_t slot = (uint16_t)(d->used_idx % (d->qnum ? d->qnum : 1));
    uint16_t head = (uint16_t)ld(d->avail + 4 + (uint64_t)slot * 2, 2);
    uint64_t total = 0;
    uint16_t idx = head;

    if (d->dev_id == VIRTIO_ID_GPU) {
        total = gpu_ctrl(d);
        uint64_t ue = d->used + 4 + (uint64_t)(d->used_idx % (d->qnum ? d->qnum : 1)) * 8;
        st(ue, (uint64_t)head, 4);
        st(ue + 4, total, 4);
        d->used_idx++;
        st(d->used + 2, (uint64_t)d->used_idx, 2);
        d->isr |= 1;
        return;
    }
    if (d->dev_id == VIRTIO_ID_CONSOLE) {
        for (int hop = 0; hop < 64; hop++) {
            uint64_t da = ld(d->desc + (uint64_t)idx * 16, 8);
            uint32_t dl = (uint32_t)ld(d->desc + (uint64_t)idx * 16 + 8, 4);
            uint16_t flags = (uint16_t)ld(d->desc + (uint64_t)idx * 16 + 12, 2);
            uint16_t nextd = (uint16_t)ld(d->desc + (uint64_t)idx * 16 + 14, 2);
            if (!(flags & 2)) {                        /* 非 DEVICE_WRITE：客机要发出去的数据 */
                uint8_t *p = g2h(da, dl);
                if (p && dl && write(1, p, dl) < 0) { /* 忽略写失败 */ }
                total += dl;
            }
            if (!(flags & 1)) break;
            idx = nextd;
        }
        d->written += total;
    } else if (d->dev_id == VIRTIO_ID_BLK) {
        /* 链：16B 头 | 数据 | 1B 状态 */
        uint64_t hdr = ld(d->desc + (uint64_t)idx * 16, 8);
        uint16_t flags = (uint16_t)ld(d->desc + (uint64_t)idx * 16 + 12, 2);
        uint16_t nextd = (uint16_t)ld(d->desc + (uint64_t)idx * 16 + 14, 2);
        uint32_t type = (uint32_t)ld(hdr, 4);
        uint64_t sector = ld(hdr + 8, 8);
        uint8_t st = 1;
        if (flags & 1) {
            uint64_t da = ld(d->desc + (uint64_t)nextd * 16, 8);
            uint32_t dl = (uint32_t)ld(d->desc + (uint64_t)nextd * 16 + 8, 4);
            uint16_t f2 = (uint16_t)ld(d->desc + (uint64_t)nextd * 16 + 12, 2);
            uint16_t nd2 = (uint16_t)ld(d->desc + (uint64_t)nextd * 16 + 14, 2);
            uint8_t *p = g2h(da, dl);
            if (g_disk_fd >= 0 && p && dl && !(f2 & 2) && type == 1) {
                ssize_t w = pwrite(g_disk_fd, p, dl, (off_t)(sector * 512));
                if (w == (ssize_t)dl) st = 0;
            } else if (g_disk_fd >= 0 && p && dl && (f2 & 2) && type == 0) {
                ssize_t r = pread(g_disk_fd, p, dl, (off_t)(sector * 512));
                if (r >= 0) { memset(p + r, 0, dl - (uint32_t)r); st = 0; }
            }
            total = dl;
            if (f2 & 1) {
                uint64_t sa = ld(d->desc + (uint64_t)nd2 * 16, 8);
                uint8_t *sp = g2h(sa, 1);
                if (sp) sp[0] = st;
            }
        } else {
            uint8_t *sp = g2h(hdr, 1);
            if (sp) sp[0] = 1;
        }
        d->written += total;
    } else {
        /* 网卡：出方向直接丢弃（相当于无对端的 link up 网卡），入方向不产生包 */
        d->written += 1;
    }

    /* 写 used ring 并推进 idx */
    uint64_t ue = d->used + 4 + (uint64_t)(d->used_idx % (d->qnum ? d->qnum : 1)) * 8;
    st(ue, (uint64_t)head, 4);
    st(ue + 4, total, 4);
    d->used_idx++;
    st(d->used + 2, (uint64_t)d->used_idx, 2);
    d->isr |= 1;
}

static uint64_t virtio_read(uint64_t pa, int *handled)
{
    if (pa < g_virtio_base || pa >= g_virtio_base + VIRTIO_STRIDE * VIRTIO_NDEV) return 0;
    uint64_t off = pa - g_virtio_base;
    unsigned dev = (unsigned)(off / VIRTIO_STRIDE);
    *handled = 1;
    return vdev_read(&g_vdev[dev], off % VIRTIO_STRIDE);
}

static int virtio_write(uint64_t pa, uint64_t v)
{
    if (pa < g_virtio_base || pa >= g_virtio_base + VIRTIO_STRIDE * VIRTIO_NDEV) return 0;
    uint64_t off = pa - g_virtio_base;
    unsigned dev = (unsigned)(off / VIRTIO_STRIDE);
    vdev_t *d = &g_vdev[dev];
    off %= VIRTIO_STRIDE;
    switch (off) {
    case 0x030: d->qsel = (uint32_t)v; break;
    case 0x038: d->qnum = (uint32_t)v; break;
    case 0x044: d->qready = (uint32_t)v; break;
    case 0x050: virtio_handle(d); break;              /* QueueNotify */
    case 0x064: d->isr &= ~(uint32_t)v; break;        /* InterruptACK */
    case 0x070:
        d->status = (uint32_t)v;
        if (v == 0) virtio_reset(d);
        break;
    case 0x080: d->desc = (d->desc & 0xffffffff00000000ull) | (uint32_t)v; break;
    case 0x084: d->desc = (d->desc & 0xffffffffull) | ((uint64_t)v << 32); break;
    case 0x090: d->avail = (d->avail & 0xffffffff00000000ull) | (uint32_t)v; break;
    case 0x094: d->avail = (d->avail & 0xffffffffull) | ((uint64_t)v << 32); break;
    case 0x0a0: d->used = (d->used & 0xffffffff00000000ull) | (uint32_t)v; break;
    case 0x0a4: d->used = (d->used & 0xffffffffull) | ((uint64_t)v << 32); break;
    default: break;
    }
    return 1;
}

static uint64_t now_cntp(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 62500000ull + (uint64_t)ts.tv_nsec * 625 / 10000;
}

static int mmio_write(uint64_t pa, uint64_t v, unsigned sz)
{
    if (virtio_write(pa, v)) return 1;
    if (pa >= GICD_PHYS && pa < GICD_PHYS + 0x1000) {
        uint64_t off = pa - GICD_PHYS;
        uint32_t val = (uint32_t)v;
        if (off == 0x000) g_cpu->gicd_ctlr = val;
        else if (off >= 0x100 && off < 0x180) g_cpu->irq_enabled |= val;      /* ISENABLER */
        else if (off >= 0x180 && off < 0x200) g_cpu->irq_enabled &= ~val;     /* ICENABLER */
        else if (off >= 0x200 && off < 0x280) g_cpu->irq_pending |= val;      /* ISPENDR */
        else if (off >= 0x280 && off < 0x300) g_cpu->irq_pending &= ~val;     /* ICPENDR */
        return 1;
    }
    if (pa >= GICC_PHYS && pa < GICC_PHYS + 0x1000) {
        uint64_t off = pa - GICC_PHYS;
        uint32_t val = (uint32_t)v;
        if (off == 0x000) g_cpu->gicc_ctlr = val;
        else if (off == 0x004) g_cpu->gicc_pmr = val;
        else if (off == 0x010) g_cpu->irq_active &= ~val;                     /* EOIR */
        return 1;
    }
    if (pa >= UART_PHYS && pa < UART_PHYS + UART_SPAN) {
        uint64_t off = pa - UART_PHYS;
        if (off == 0) {             /* DR：字符输出 */
            putchar((int)(v & 0xff));
            fflush(stdout);
        }
        return 1;
    }
    return 0;
}

static uint64_t mmio_read(uint64_t pa, unsigned sz, int *handled)
{
    if (pa >= g_virtio_base && pa < g_virtio_base + VIRTIO_STRIDE * VIRTIO_NDEV)
        return virtio_read(pa, handled);
    if (pa >= GICD_PHYS && pa < GICD_PHYS + 0x1000) {
        uint64_t off = pa - GICD_PHYS;
        *handled = 1;
        if (off == 0x000) return g_cpu->gicd_ctlr;
        if (off == 0x008) return 0x0200043Bull;                               /* IIDR */
        if (off >= 0x100 && off < 0x180) return g_cpu->irq_enabled;
        if (off >= 0x200 && off < 0x280) return g_cpu->irq_pending;
        if (off >= 0x400 && off < 0x800) return 0xa0a0a0a0ull;                /* IPRIORITYR */
        if (off >= 0x800 && off < 0xC00) return 0x01010101ull;                /* ITARGETSR */
        return 0;
    }
    if (pa >= GICC_PHYS && pa < GICC_PHYS + 0x1000) {
        uint64_t off = pa - GICC_PHYS;
        *handled = 1;
        if (off == 0x000) return g_cpu->gicc_ctlr;
        if (off == 0x004) return g_cpu->gicc_pmr;
        if (off == 0x00C) {                                                   /* IAR */
            uint32_t ready = g_cpu->irq_pending & g_cpu->irq_enabled & ~g_cpu->irq_active;
            for (int i = 0; i < 32; i++) {
                if (ready & (1u << i)) {
                    g_cpu->irq_pending &= ~(1u << i);
                    g_cpu->irq_active |= (1u << i);
                    return (uint64_t)i;
                }
            }
            return 1023;                                                      /* spurious */
        }
        if (off == 0x010) return g_cpu->irq_active;
        return 0;
    }
    if (pa >= UART_PHYS && pa < UART_PHYS + UART_SPAN) {
        uint64_t off = pa - UART_PHYS;
        *handled = 1;
        switch (off) {
        case 0x18: return 0x90;     /* FR：TX FIFO 空、RX FIFO 空 */
        case 0x30: return 0x300;    /* CR：TX/RX 使能 */
        default:   return 0;
        }
    }
    *handled = 0;
    return 0;
}

static uint64_t translate(uint64_t va, int is_exec)
{
    if (!mmu_on()) return va;
    uint64_t pa = mmu_walk(va);
    if (!pa) {
        g_cpu->far = va;
        g_cpu->esr = 0x96000004u | (is_exec ? 0x2000000u : 0);
        longjmp(g_fault, 1);
    }
    return pa;
}

static uint8_t *g2h(uint64_t a, uint64_t len)
{
    if (a < g_base) return NULL;
    uint64_t off = a - g_base;
    if (off > g_size || len > g_size - off) return NULL;
    return g_ram + off;
}

static uint64_t ld(uint64_t va, unsigned sz)
{
    uint64_t a = translate(va, 0);
    int handled = 0;
    uint64_t m = mmio_read(a, sz, &handled);
    if (handled) return m;
    /* 页表遍历本身也走这条路，所以 MMU 打开后 tbl 一定是物理地址 */
    uint8_t *p = g2h(a, sz);
    uint64_t v = 0;
    if (!p) {
        g_cpu->far = va;
        g_cpu->esr = 0x96000004u;
        longjmp(g_fault, 1);
    }
    memcpy(&v, p, sz);
    if (g_trace && va >= 0x3ffeee0ull && va < 0x3ffeee8ull)
        fprintf(stderr, "  [ld] va=%llx sz=%u v=%llx pc=%llx insn=%08x\n",
                (unsigned long long)va, sz, (unsigned long long)v,
                (unsigned long long)g_cpu->pc, g_cur_insn);
    return v;
}
static void st(uint64_t va, uint64_t v, unsigned sz)
{
    if (g_trace && va >= 0x3ffeee0ull && va < 0x3ffeee8ull)
        fprintf(stderr, "  [st] va=%llx sz=%u v=%llx pc=%llx insn=%08x\n",
                (unsigned long long)va, sz, (unsigned long long)v,
                (unsigned long long)g_cpu->pc, g_cur_insn);
    uint64_t a = translate(va, 0);
    if (mmio_write(a, v, sz)) return;
    uint8_t *p = g2h(a, sz);
    if (!p) {
        g_cpu->far = va;
        g_cpu->esr = 0x96000064u;   /* write fault */
        longjmp(g_fault, 1);
    }
    memcpy(p, &v, sz);
}


/* 数据寄存器 31 是 ZR（读 0、写丢弃）；SP 只在“基址/加减”位置出现，由 rreg/wreg 处理 */
static uint64_t zr_read(const cpu_t *c, int n) { return n == 31 ? 0ull : c->x[n]; }
static void zr_write(cpu_t *c, int n, uint64_t v) { if (n != 31) c->x[n] = v; }

static uint64_t rreg(cpu_t *c, int n) { return n == 31 ? c->sp : c->x[n]; }
static void wreg(cpu_t *c, int n, uint64_t v)
{
    if (n == 31) c->sp = v; else c->x[n] = v;
}

/* AArch64 逻辑立即数解码（ARM ARM DecodeBitMasks） */
static uint64_t decode_bit_masks(unsigned n, unsigned imms, unsigned immr, int bits)
{
    unsigned x = (n << 6) | ((~imms) & 0x3f);
    int len = 31 - __builtin_clz(x);
    if (len < 1) return 0;
    unsigned size = 1u << len;
    unsigned S = imms & (size - 1);
    unsigned R = immr & (size - 1);
    uint64_t welem = (S == size - 1) ? ~0ull : ((1ull << (S + 1)) - 1);
    uint64_t elem;
    if (R == 0) elem = welem;
    else elem = (welem >> R) | (welem << (size - R));
    if (size < 64) elem &= ((1ull << size) - 1);
    uint64_t out = 0;
    for (int i = 0; i < bits; i += (int)size) out |= elem << i;
    return out;
}

static uint32_t bswap32(uint32_t v)
{
    return ((v & 0xff000000u) >> 24) | ((v & 0x00ff0000u) >> 8) |
           ((v & 0x0000ff00u) << 8) | ((v & 0x000000ffu) << 24);
}

static uint64_t sx(uint64_t v, unsigned bits)
{
    if (bits >= 64) return v;
    uint64_t m = 1ull << (bits - 1);
    return (v ^ m) - m;
}

/* 带进位的加法：结果 + N/Z/C/V。 */
static uint64_t addc(uint64_t a, uint64_t b, int carry, int is64, uint32_t *flags)
{
    if (is64) {
        uint64_t r = a + b + (uint64_t)carry;
        uint32_t f = 0;
        if (r == 0) f |= 4;
        if (((a ^ r) & (b ^ r)) >> 63) f |= 1;
        if (r < a || (carry && r == a)) f |= 2;
        if (r >> 63) f |= 8;
        *flags = f;
        return r;
    }
    uint32_t a32 = (uint32_t)a, b32 = (uint32_t)b;
    uint32_t r = a32 + b32 + (uint32_t)carry;
    uint32_t f = 0;
    if (r == 0) f |= 4;
    if (((a32 ^ r) & (b32 ^ r)) >> 31) f |= 1;
    if (r < a32 || (carry && r == a32)) f |= 2;
    if (r >> 31) f |= 8;
    *flags = f;
    return r;
}

static int cond_ok(uint32_t cond, uint32_t f)
{
    int n = (f >> 3) & 1, z = (f >> 2) & 1, c = (f >> 1) & 1, v = f & 1;
    switch (cond) {
    case 0x0: return z;
    case 0x1: return !z;
    case 0x2: return c;
    case 0x3: return !c;
    case 0x4: return n;
    case 0x5: return !n;
    case 0x6: return v;
    case 0x7: return !v;
    case 0x8: return c && !z;
    case 0x9: return !c || z;
    case 0xa: return n == v;
    case 0xb: return n != v;
    case 0xc: return !z && n == v;
    case 0xd: return z || n != v;
    case 0xe: return 1;
    default:  return 0;
    }
}

static uint64_t shift_reg(uint64_t v, uint32_t type, uint32_t amt, int is64)
{
    uint64_t m = is64 ? ~0ull : 0xffffffffull;
    if (!type) return (v << amt) & m;
    if (type == 1) return (v & m) >> amt;
    /* ASR：按符号位填 */
    if (!is64) return (uint32_t)((int32_t)(uint32_t)v >> amt);
    return (uint64_t)((int64_t)v >> amt);
}

/* 系统调用：x8 编号，x0..x5 参数，返回值写回 x0。 */
static int do_svc(cpu_t *c)
{
    uint64_t nr = c->x[8];
    switch (nr) {
    case 64: { /* write */
        uint64_t fd = c->x[0], buf = c->x[1], len = c->x[2];
        uint8_t *p = g2h(buf, len);
        if (!p) { c->x[0] = (uint64_t)-EFAULT; break; }
        ssize_t n = write((int)fd, p, len);
        c->x[0] = n < 0 ? (uint64_t)-errno : (uint64_t)n;
        break;
    }
    case 63: { /* read */
        uint64_t fd = c->x[0], buf = c->x[1], len = c->x[2];
        uint8_t *p = g2h(buf, len);
        if (!p) { c->x[0] = (uint64_t)-EFAULT; break; }
        ssize_t n = read((int)fd, p, len);
        c->x[0] = n < 0 ? (uint64_t)-errno : (uint64_t)n;
        break;
    }
    case 214: /* brk：客机只调到当前堆顶，返回同一个值 */
        c->x[0] = c->x[0] ? c->x[0] : g_base + g_size / 2;
        break;
    case 113: { /* clock_gettime(clk, ts) */
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        uint64_t tsg = c->x[1];
        st(tsg, (uint64_t)ts.tv_sec, 8);
        st(tsg + 8, (uint64_t)ts.tv_nsec, 8);
        c->x[0] = 0;
        break;
    }
    case 93: /* exit */
    case 94: /* exit_group */
        return (int)c->x[0];
    default:
        fprintf(stderr, "venus: 未实现的系统调用 %llu\n", (unsigned long long)nr);
        return 127;
    }
    return -1;
}

/* MRS/MSR 的系统寄存器编号：op0<<14 | op1<<11 | CRn<<7 | CRm<<3 | op2。 */
static uint32_t sysreg_id(uint32_t insn)
{
    return (((insn >> 19) & 3) << 14) | (((insn >> 16) & 7) << 11) |
           (((insn >> 12) & 15) << 7) | (((insn >> 8) & 15) << 3) | ((insn >> 5) & 7);
}

static int sysreg_read(cpu_t *c, uint32_t id, uint64_t *out)
{
    switch (id) {
    case 0xC080: *out = c->sctlr; return 1;                 /* SCTLR_EL1 */
    case 0xC100: *out = c->ttbr0; return 1;                 /* TTBR0_EL1 */
    case 0xC101: *out = c->ttbr1; return 1;                 /* TTBR1_EL1 */
    case 0xC102: *out = c->tcr; return 1;                   /* TCR_EL1 */
    case 0xC510: *out = c->mair; return 1;                  /* MAIR_EL1 */
    case 0xC600: *out = c->vbar; return 1;                  /* VBAR_EL1 */
    case 0xC201: *out = c->elr; return 1;                   /* ELR_EL1 */
    case 0xC200: *out = c->spsr; return 1;                  /* SPSR_EL1 */
    case 0xC210: *out = c->sp_el0; return 1;                /* SP_EL0 */
    case 0xC290: *out = c->esr; return 1;                   /* ESR_EL1 */
    case 0xC300: *out = c->far; return 1;                   /* FAR_EL1 */
    case 0xC222: *out = (uint64_t)c->el << 2; return 1;     /* CurrentEL */
    case 0xC220: *out = (c->el ? 1u : 0u); return 1;        /* SPSel */
    case 0xDA11: *out = c->daif; return 1;                  /* DAIF */
    case 0xC000: *out = 0x410FD034ull; return 1;            /* MIDR_EL1：Cortex-A53 样式 */
    case 0xC005: *out = 0x80000000ull; return 1;            /* MPIDR_EL1 */
    case 0xC020: *out = 0x0000000000000011ull; return 1;    /* ID_AA64PFR0：EL0/EL1 AArch64 */
    case 0xDF11: *out = c->cntp_ctl; return 1;              /* CNTP_CTL_EL0 */
    case 0xDF1A: *out = c->cntp_cval; return 1;             /* CNTP_CVAL_EL0 */
    case 0xDF10: {                                           /* CNTP_TVAL_EL0 */
        uint64_t now = now_cntp();
        *out = c->cntp_cval > now ? c->cntp_cval - now : 0;
        return 1;
    }
    case 0xDE00: *out = 62500000ull; return 1;              /* CNTFRQ_EL0 = 62.5 MHz */
    case 0xDE01: *out = now_cntp(); return 1;               /* CNTPCT_EL0 */
    case 0xC210 + 1: *out = c->sp; return 1;                /* SP_EL1（编码占位，按实际改） */
    default: return 0;
    }
}

static int sysreg_write(cpu_t *c, uint32_t id, uint64_t v)
{
    switch (id) {
    case 0xC080: c->sctlr = v; return 1;
    case 0xC100: c->ttbr0 = v; return 1;
    case 0xC101: c->ttbr1 = v; return 1;
    case 0xC102: c->tcr = v; return 1;
    case 0xC510: c->mair = v; return 1;
    case 0xC600: c->vbar = v; return 1;
    case 0xC201: c->elr = v; return 1;
    case 0xC200: c->spsr = v; return 1;
    case 0xC210: c->sp_el0 = v; return 1;
    case 0xC290: c->esr = v; return 1;
    case 0xC300: c->far = v; return 1;
    case 0xDA11: c->daif = (uint32_t)v; return 1;
    case 0xDF11: c->cntp_ctl = v; return 1;
    case 0xDF1A: c->cntp_cval = v; return 1;
    case 0xDF10: c->cntp_cval = now_cntp() + v; return 1;    /* TVAL = 相对时间 */
    default: return 0;   /* 只读或未实现的写，静默忽略：内核写 PMCR 之类的很常见 */
    }
}

static void trace(const cpu_t *c, uint32_t insn)
{
    if (!g_trace) return;
    fprintf(stderr, "pc=%08llx insn=%08x x0=%llx x8=%llx x9=%llx sp=%llx nzcv=%x\n",
            (unsigned long long)c->pc, insn, (unsigned long long)c->x[0],
            (unsigned long long)c->x[8], (unsigned long long)c->x[9],
            (unsigned long long)c->sp, c->nzcv);
    if (getenv("VENUS_S7")) fprintf(stderr, "   s7=%08llx\n", (unsigned long long)(uint32_t)c->v[7]);
}

/* 异常类别：0=同步 1=IRQ 2=FIQ 3=SError */
#define EX_SYNC 0
#define EX_IRQ  1

/* 投递异常到 EL1；from_lower 表示从 EL0 陷入。 */
static void take_exception(cpu_t *c, int from_lower, int kind,
                           uint64_t elr, uint32_t esr, uint64_t far)
{
    uint64_t vec = c->vbar & ~0x7ffull;
    uint64_t off = from_lower ? (0x400 + 0x80 * kind) : (0x200 + 0x80 * kind);
    c->elr = elr;
    c->spsr = ((uint64_t)c->nzcv << 28) | ((uint64_t)c->el << 2) |
              (c->el == 0 ? 0x0 : 0x5);   /* EL0t 或 EL1h */
    c->esr = esr;
    c->far = far;
    if (c->el == 0) {          /* 换栈：EL0 用 SP_EL0，陷入后切到 SP_EL1 */
        c->sp_el0 = c->sp;
        c->sp = c->sp_el1;
    }
    c->el = 1;
    c->daif |= 0x3c0;          /* 进入 Handler 默认屏蔽 D/A/I/F */
    c->pc = vec + off;
}

/* 执行一条指令；返回 -1 表示继续，>=0 表示客机退出码。 */
/* 浮点位模式与宿主 float/double 互转，顺带实现 FP 比较的 NZCV 语义
 * （unordered 时 C=1,Z=0,N=0,V=1，这是 AArch64 与 IEEE754 的约定）。 */
static float fp_f(uint64_t b) { uint32_t u = (uint32_t)b; float f; memcpy(&f, &u, 4); return f; }
static uint64_t fp_f_bits(float f) { uint32_t u; memcpy(&u, &f, 4); return u; }
static double fp_d(uint64_t b) { double d; memcpy(&d, &b, 8); return d; }
static uint64_t fp_d_bits(double d) { uint64_t u; memcpy(&u, &d, 8); return u; }
static uint32_t fp_cmp_flags(int lt, int eq, int gt, int un)
{
    /* 与整数运算共用 4 位打包格式（n=bit3 z=bit2 c=bit1 v=bit0），cond_ok 按这个读。
     * N 取 a-b 的符号位：LT 时 N=1，GT 时 N=0，否则 GT/LT 会同时成立。 */
    if (un) return (0u << 3) | (0u << 2) | (1u << 1) | 1u;   /* unordered: N=0 Z=0 C=1 V=1 */
    return ((uint32_t)lt << 3) | ((uint32_t)eq << 2) | ((uint32_t)(gt || eq) << 1);
}

/* 载入后的扩展：opc=1 零扩展，opc=2/3 有符号（LDRSW/LDRSB/LDRSH 写满 64 位） */
static uint64_t extend_loaded(uint64_t v, unsigned size, unsigned opc, int rt64)
{
    if (opc & 2) {
        switch (size) {
        case 1: v = (uint64_t)(int64_t)(int8_t)v; break;
        case 2: v = (uint64_t)(int64_t)(int16_t)v; break;
        case 4: v = (uint64_t)(int64_t)(int32_t)v; break;
        default: break;
        }
        return v;
    }
    return rt64 ? v : (uint32_t)v;
}

static uint32_t g_cur_insn;

static int step(cpu_t *c)
{
    uint32_t insn = (uint32_t)ld(c->pc, 4);
    g_cur_insn = insn;
    uint32_t sf = insn >> 31;
    int is64 = (int)sf;
    uint32_t rd = insn & 31, rn = (insn >> 5) & 31, rm = (insn >> 16) & 31;
    uint64_t next = c->pc + 4;

    trace(c, insn);

    /* MRS / MSR (寄存器) */
    if ((insn & 0xffc00000) == 0xd5000000) {
        uint32_t id = sysreg_id(insn);
        if (insn & 0x00200000) {          /* MRS */
            uint64_t v = 0;
            if (!sysreg_read(c, id, &v)) v = 0;
            c->x[rd] = v;
        } else {                          /* MSR */
            sysreg_write(c, id, c->x[rd]);
        }
        c->pc = next;
        return -1;
    }

    /* NOP / HINT */
    if (insn == 0xd503201f) { c->pc = next; return -1; }

    /* MSR 立即数（SPSel / DAIFSet / DAIFClr） */
    if ((insn & 0xfff8f01f) == 0xd500401f) {
        uint32_t op1 = (insn >> 16) & 7, op2 = (insn >> 5) & 7, crm = (insn >> 8) & 0xf;
        if (op1 == 0 && op2 == 5) {                       /* SPSel */
            if (crm & 1) { if (c->el == 1) { c->sp_el0 = c->sp; c->sp = c->sp_el1; } }
            else         { if (c->el == 1) { c->sp_el1 = c->sp; c->sp = c->sp_el0; } }
        } else if (op1 == 3 && op2 == 6) {                /* DAIFSet */
            c->daif |= crm << 6;
        } else if (op1 == 3 && op2 == 7) {                /* DAIFClr */
            c->daif &= ~(crm << 6);
        }
        c->pc = next;
        return -1;
    }

    /* SVC：EL0 且已装向量表时走真异常，保证用户态/内核态语义正确 */
    if ((insn & 0xffe0001f) == 0xd4000001) {
        if (c->el == 0 && c->vbar) {
            take_exception(c, 1, EX_SYNC, next, 0x56000000u | (insn & 0xffff), 0);
            return -1;
        }
        int rc = do_svc(c);
        if (rc >= 0) return rc;
        c->pc = next;
        return -1;
    }

    /* ERET */
    if (insn == 0xd69f03e0) {
        uint32_t target = (uint32_t)(c->spsr & 0xf);
        uint64_t newpc = c->elr;
        c->nzcv = (uint32_t)((c->spsr >> 28) & 0xf);
        c->daif = (uint32_t)((c->spsr >> 6) & 0xf) << 6;
        c->el = (target >> 2) & 3;
        if (c->el == 0) { c->sp_el1 = c->sp; c->sp = c->sp_el0; }
        c->pc = newpc;
        return -1;
    }

    /* B / BL */
    if ((insn & 0x7c000000) == 0x14000000) {
        uint64_t off = sx(insn & 0x03ffffff, 26) << 2;
        if (insn >> 31) c->x[30] = next;
        c->pc = c->pc + off;
        return -1;
    }

    /* B.cond */
    if ((insn & 0xff000010) == 0x54000000) {
        uint32_t cond = insn & 0xf;
        if (cond_ok(cond, c->nzcv)) {
            c->pc = c->pc + (sx((insn >> 5) & 0x7ffff, 19) << 2);
        } else {
            c->pc = next;
        }
        return -1;
    }

    /* CBZ / CBNZ */
    if ((insn & 0x7e000000) == 0x34000000) {
        uint64_t v = is64 ? c->x[rd] : (uint32_t)c->x[rd];
        int nz = (insn >> 24) & 1;
        int zero = (v == 0);
        if (zero != nz) {
            c->pc = c->pc + (sx((insn >> 5) & 0x7ffff, 19) << 2);
        } else {
            c->pc = next;
        }
        return -1;
    }

    /* BR / BLR / RET */
    if ((insn & 0xfffffc1f) == 0xd61f0000) { c->pc = c->x[rn]; return -1; }
    if ((insn & 0xfffffc1f) == 0xd63f0000) {
        uint64_t t = c->x[rn];
        c->x[30] = next;
        c->pc = t;
        return -1;
    }
    if ((insn & 0xfffffc1f) == 0xd65f0000) { c->pc = c->x[rn]; return -1; }

    /* AND / ORR / EOR / ANDS 立即数（位掩码形式） */
    if ((insn & 0x1f800000) == 0x12000000) {
        uint32_t opc = (insn >> 29) & 3;
        unsigned n = (insn >> 22) & 1;
        unsigned immr = (insn >> 16) & 0x3f;
        unsigned imms = (insn >> 10) & 0x3f;
        unsigned bits = is64 ? 64 : 32;
        uint64_t mask = decode_bit_masks(n, imms, immr, (int)bits);
        if (bits == 32) mask &= 0xffffffffull;
        uint64_t a = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        uint64_t r;
        if (opc == 0) r = a & mask;
        else if (opc == 1) r = a | mask;
        else if (opc == 2) r = a ^ mask;
        else {
            /* ANDS：C=V=0，N/Z 按结果宽度 */
            r = a & mask;
            uint64_t sign = is64 ? (r >> 63) & 1 : (((uint32_t)r) >> 31) & 1;
            uint64_t zero = (is64 ? r == 0 : (uint32_t)r == 0) ? 1 : 0;
            c->nzcv = (uint32_t)((sign << 3) | (zero << 2));
        }
        c->x[rd] = is64 ? r : (uint32_t)r;
        c->pc = next;
        return -1;
    }

    /* MOVZ / MOVN / MOVK */
    if ((insn & 0x1f800000) == 0x12800000) {
        int opc = (insn >> 29) & 3;
        uint32_t hw = (insn >> 21) & 3;
        uint64_t imm = (uint64_t)((insn >> 5) & 0xffff) << (hw * 16);
        if (opc == 2) { /* MOVZ */
            c->x[rd] = imm;
        } else if (opc == 0) { /* MOVN */
            c->x[rd] = ~imm;
        } else { /* MOVK */
            uint64_t mask = 0xffffull << (hw * 16);
            c->x[rd] = (c->x[rd] & ~mask) | imm;
        }
        c->x[rd] = is64 ? c->x[rd] : (uint32_t)c->x[rd];
        c->pc = next;
        return -1;
    }

    /* ADR / ADRP */
    if ((insn & 0x1f000000) == 0x10000000) {
        // ADR/ADRP 的立即数是 immhi:immlo —— immlo 占最低两位，不是最高两位。
        uint64_t imm = sx((((insn >> 5) & 0x7ffff) << 2) | ((insn >> 29) & 3), 21);
        if (insn >> 31) { /* ADRP */
            c->x[rd] = (c->pc & ~0xfffull) + (imm << 12);
        } else {
            c->x[rd] = c->pc + imm;
        }
        c->pc = next;
        return -1;
    }

    /* ADD/SUB 立即数 */
    if ((insn & 0x1f000000) == 0x11000000) {
        int sub = (insn >> 30) & 1;
        int setf = (insn >> 29) & 1;
        uint64_t imm = (insn >> 10) & 0xfff;
        if ((insn >> 22) & 1) imm <<= 12;
        // 立即数加减里 Rn=31 表示 sp（这是 AArch64 少见的 31 号寄存器双关语义）。
        uint64_t a = rreg(c, (int)rn);
        if (!is64) a = (uint32_t)a;
        uint64_t b = sub ? ~imm : imm;
        int carry = sub ? 1 : 0;
        uint32_t f = 0;
        uint64_t r = addc(a, b, carry, is64, &f);
        if (!is64) r = (uint32_t)r;
        if (setf) c->nzcv = f;
        if (rd == 31 && !setf) { wreg(c, 31, r); } else if (rd != 31) { c->x[rd] = r; }
        c->pc = next;
        return -1;
    }

    /* ADD/SUB 扩展寄存器：cmp w3, w11, uxth 这类由 C 代码的窄类型比较生成 */
    if ((insn & 0x1f200000) == 0x0b200000) {
        int sub = (insn >> 30) & 1;
        int setf = (insn >> 29) & 1;
        unsigned option = (insn >> 22) & 7;
        unsigned shift = (insn >> 10) & 7;
        uint64_t raw = (rm == 31) ? 0 : c->x[rm];
        unsigned width = 8u << (option & 3);
        uint64_t v;
        if (width >= 64) v = raw;
        else {
            uint64_t m = (1ull << width) - 1;
            v = raw & m;
            if (option & 4) {                        /* 有符号扩展 */
                if (v & (1ull << (width - 1))) v |= ~m;
            }
        }
        v <<= shift;
        if (!is64) v = (uint32_t)v;
        uint64_t a = rreg(c, (int)rn);
        if (!is64) a = (uint32_t)a;
        uint32_t f = 0;
        uint64_t r = addc(a, sub ? ~v : v, sub ? 1 : 0, is64, &f);
        if (!is64) r = (uint32_t)r;
        if (setf) c->nzcv = f;
        if (rd == 31 && !setf) { wreg(c, 31, r); } else if (rd != 31) { c->x[rd] = r; }
        c->pc = next;
        return -1;
    }

    /* ADD/SUB 寄存器 */
    if ((insn & 0x1f200000) == 0x0b000000) {
        int sub = (insn >> 30) & 1;
        int setf = (insn >> 29) & 1;
        uint64_t b = shift_reg(c->x[rm], (insn >> 22) & 3, (insn >> 10) & 0x3f, is64);
        uint64_t a = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        uint32_t f = 0;
        uint64_t r = addc(a, sub ? ~b : b, sub ? 1 : 0, is64, &f);
        if (!is64) r = (uint32_t)r;
        if (setf) c->nzcv = f;
        if (rd == 31 && !setf) { wreg(c, 31, r); } else if (rd != 31) { c->x[rd] = r; }
        c->pc = next;
        return -1;
    }

    /* 逻辑运算 AND/ORR/EOR (寄存器，移位) */
    if ((insn & 0x1f000000) == 0x0a000000 && ((insn >> 21) & 1) == 0) {
        int opc = (insn >> 29) & 3;
        uint64_t a = c->x[rn], b = shift_reg(c->x[rm], (insn >> 22) & 3, (insn >> 10) & 0x3f, is64);
        uint64_t r = opc == 0 ? (a & b) : opc == 1 ? (a | b) : (a ^ b);
        if (!is64) r = (uint32_t)r;
        if (opc == 3) { /* ANDS */
            c->nzcv = (r == 0 ? 4u : 0u) | (is64 ? ((r >> 63) ? 8u : 0u) : (((uint32_t)r >> 31) ? 8u : 0u));
        } else if (rd != 31) {
            c->x[rd] = r;
        }
        c->pc = next;
        return -1;
    }

    /* UBFM / SBFM / BFM：编译器生成 lsl/lsr/asr/ubfx/sbfx/bfi 全靠它 */
    if ((insn & 0x1f800000) == 0x13000000) {
        uint32_t opc = (insn >> 29) & 3;   /* 0=SBFM 1=BFM 2=UBFM */
        uint32_t immr = (insn >> 16) & 0x3f, imms = (insn >> 10) & 0x3f;
        unsigned bits = is64 ? 64 : 32;
        uint64_t src = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        uint64_t mask = is64 ? ~0ull : 0xffffffffull;
        uint64_t r;
        int width = (int)(imms - immr) + 1;
        if (!is64) {
            immr &= 31; imms &= 31;
            width = (int)(imms - immr) + 1;
        }
        if (imms < immr) width += (int)bits;
        if (opc == 2) {                    /* UBFM */
            uint64_t field = (src >> immr) | (immr ? (src << (bits - immr)) : 0);
            r = width >= (int)bits ? field : (field & ((1ull << width) - 1));
        } else if (opc == 0) {             /* SBFM */
            uint64_t field = (src >> immr) | (immr ? (src << (bits - immr)) : 0);
            if (width < (int)bits) field &= ((1ull << width) - 1);
            r = sx(field, (unsigned)width);
        } else {                            /* BFM / BFI / BFXIL */
            unsigned R = immr & (bits - 1), S = imms & (bits - 1);
            int w = (int)S - (int)R + 1;
            if (w <= 0) w += (int)bits;
            uint64_t fmask = (w >= (int)bits) ? mask : ((1ull << w) - 1);
            uint64_t v = is64 ? c->x[rn] : (uint32_t)c->x[rn];
            uint64_t rot = (R == 0) ? v : ((v >> R) | (v << (bits - R)));
            r = (c->x[rd] & ~fmask) | (rot & fmask);
        }
        c->x[rd] = r & mask;
        c->pc = next;
        return -1;
    }

    /* LSLV / LSRV / ASRV / RORV：寄存器指定移位量（op = bits[15:10]） */
    if ((insn & 0x7fe0f000u) == 0x1ac02000u) {
        uint32_t op = (insn >> 10) & 3;
        unsigned width = is64 ? 64u : 32u;
        unsigned sh = (unsigned)(c->x[rm] & (width - 1));
        uint64_t v = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        switch (op) {
        case 0x0: v = v << sh; break;                        /* LSLV */
        case 0x1: v = v >> sh; break;                        /* LSRV */
        case 0x2:                                            /* ASRV */
            v = is64 ? (uint64_t)((int64_t)v >> sh) : (uint32_t)((int32_t)(uint32_t)v >> sh);
            break;
        case 0x3:                                            /* RORV */
            v = sh ? ((v >> sh) | (v << (width - sh))) : v;
            break;
        default: goto shift_done;
        }
        wreg(c, (int)rd, is64 ? v : (uint32_t)v);
        c->pc = next;
        return -1;
    }
shift_done:

    /* MADD / MSUB */
    if ((insn & 0x1f000000) == 0x1b000000) {
        uint32_t ra = (insn >> 10) & 31;
        uint64_t a = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        uint64_t b = is64 ? c->x[rm] : (uint32_t)c->x[rm];
        uint64_t add = is64 ? c->x[ra] : (uint32_t)c->x[ra];
        uint64_t r = (insn >> 15) & 1 ? add - a * b : add + a * b;
        c->x[rd] = is64 ? r : (uint32_t)r;
        c->pc = next;
        return -1;
    }

    /* UMULH / SMULH（只有 64 位形式） */
    if ((insn & 0xffe0fc00) == 0x9bc00000) {
        __int128 p = (__int128)c->x[rn] * (__int128)c->x[rm];
        c->x[rd] = (uint64_t)(p >> 64);
        c->pc = next;
        return -1;
    }
    if ((insn & 0xffe0fc00) == 0x9b400000) {
        __int128 p = (__int128)(int64_t)c->x[rn] * (__int128)(int64_t)c->x[rm];
        c->x[rd] = (uint64_t)(p >> 64);
        c->pc = next;
        return -1;
    }

    /* UDIV / SDIV */
    if ((insn & 0xffe0fc00) == 0x1ac00800 || (insn & 0xffe0fc00) == 0x9ac00800) {
        uint64_t a = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        uint64_t b = is64 ? c->x[rm] : (uint32_t)c->x[rm];
        uint64_t r = b == 0 ? 0 : (is64 ? a / b : (uint32_t)a / (uint32_t)b);
        c->x[rd] = is64 ? r : (uint32_t)r;
        c->pc = next;
        return -1;
    }
    if ((insn & 0xffe0fc00) == 0x1ac00c00 || (insn & 0xffe0fc00) == 0x9ac00c00) {
        int64_t a = is64 ? (int64_t)c->x[rn] : (int32_t)(uint32_t)c->x[rn];
        int64_t b = is64 ? (int64_t)c->x[rm] : (int32_t)(uint32_t)c->x[rm];
        uint64_t r;
        if (b == 0) r = 0;
        else if (b == -1) r = (uint64_t)(-a);
        else r = is64 ? (uint64_t)(a / b) : (uint32_t)((int32_t)a / (int32_t)b);
        c->x[rd] = is64 ? r : (uint32_t)r;
        c->pc = next;
        return -1;
    }

    /* CSEL / CSINC / CSINV / CSNEG */
    if ((insn & 0x1fe00800) == 0x1a800000) {
        uint32_t cond = (insn >> 12) & 0xf;
        uint32_t op = (insn >> 10) & 3;    /* 0=CSEL 1=CSINC 2=CSINV 3=CSNEG */
        uint64_t alt = c->x[rm];
        if (op == 1) alt += 1;
        else if (op == 2) alt = ~alt;
        else if (op == 3) alt = (uint64_t)(-(int64_t)alt);
        uint64_t v = cond_ok(cond, c->nzcv) ? c->x[rn] : alt;
        c->x[rd] = is64 ? v : (uint32_t)v;
        c->pc = next;
        return -1;
    }

    /* REV / REV16 / REV32 / CLZ / RBIT */
    if ((insn & 0x7ffff000) == 0x5ac00000) {
        uint32_t opc = (insn >> 10) & 0x1f;
        uint64_t v = is64 ? c->x[rn] : (uint32_t)c->x[rn];
        uint64_t r = 0;
        if (opc == 0) {                    /* RBIT */
            for (int i = 0; i < (is64 ? 64 : 32); i++) r |= ((v >> i) & 1) << ((is64 ? 63 : 31) - i);
        } else if (opc == 1) {              /* REV16 */
            for (int i = 0; i < (is64 ? 4 : 2); i++) {
                uint16_t h = (uint16_t)(v >> (16 * i));
                r |= (uint64_t)((h >> 8) | (h << 8)) << (16 * i);
            }
        } else if (opc == 2) {              /* REV32 (64 位时按 32 位块反转) */
            if (is64) {
                // REV32 在 64 位下按两个 32 位字各自反转：高字来自原低字。
                r = ((uint64_t)bswap32((uint32_t)v) << 32) | bswap32((uint32_t)(v >> 32));
            } else {
                r = bswap32((uint32_t)v);
            }
        } else if (opc == 4) {              /* CLZ */
            int n = is64 ? 64 : 32;
            r = (uint64_t)n;
            for (int i = n - 1; i >= 0; i--) {
                if ((v >> i) & 1) { r = (uint64_t)(n - 1 - i); break; }
            }
        } else if (opc == 5) {              /* CLS */
            int n = is64 ? 64 : 32;
            int sign = (int)((v >> (n - 1)) & 1);
            r = (uint64_t)n;
            for (int i = n - 1; i >= 0; i--) {
                if ((int)((v >> i) & 1) != sign) { r = (uint64_t)(n - 1 - i); break; }
            }
        } else if (opc == 3) {              /* REV：字节序反转 */
            for (int i = 0; i < (is64 ? 8 : 4); i++) r |= ((v >> (8 * i)) & 0xff) << (8 * ((is64 ? 7 : 3) - i));
        }
        c->x[rd] = is64 ? r : (uint32_t)r;
        c->pc = next;
        return -1;
    }

    /* FP/SIMD 的 imm9 形式（unscaled / post-index / pre-index）：先于整数分支，
       str d8,[sp,#-0x20]! 这类由浮点函数序言生成，误当整数会写坏通用寄存器。 */
    if ((insn & 0x3b200000u) == 0x38000000u && ((insn >> 26) & 1)) {
        unsigned sz = 1u << ((insn >> 30) & 3);
        int load = (int)((insn >> 22) & 1);
        uint32_t mode9 = (insn >> 10) & 3;
        int64_t off = sx((insn >> 12) & 0x1ff, 9);
        uint64_t base = rreg(c, (int)rn);
        uint64_t addr = (mode9 == 1) ? base : base + (uint64_t)off;
        if (load) c->v[rd] = ld(addr, sz) & (sz == 8 ? ~0ull : 0xffffffffull);
        else st(addr, c->v[rd], sz);
        if (mode9 == 1 || mode9 == 3) wreg(c, (int)rn, base + (uint64_t)off);
        c->pc = next;
        return -1;
    }

    /* LDR / STR 单寄存器的 pre/post-index（imm9） */
    if ((insn & 0x3b200000) == 0x38000000) {
        unsigned size = 1u << ((insn >> 30) & 3);
        unsigned opc = (insn >> 22) & 3;
        uint32_t mode9 = (insn >> 10) & 3;      /* 0=unscaled 1=post 2=unprivileged 3=pre */
        int64_t off = sx((insn >> 12) & 0x1ff, 9);
        uint64_t base = rreg(c, (int)rn);
        uint64_t addr = (mode9 == 1) ? base : base + (uint64_t)off;
        if (opc) {
            zr_write(c, (int)rd, extend_loaded(ld(addr, size), size, opc, is64));
        } else {
            st(addr, zr_read(c, (int)rd), size);
        }
        if (mode9 == 1 || mode9 == 3) wreg(c, (int)rn, base + (uint64_t)off);
        c->pc = next;
        return -1;
    }

    /* LDR / STR（register offset：ldr w9, [x8, x9] / strb w0, [x1, x2, lsl #2]） */
    if ((insn & 0x3b200c00u) == 0x38200800u) {
        unsigned size = 1u << ((insn >> 30) & 3);
        unsigned opc = (insn >> 22) & 3;
        unsigned option = (insn >> 13) & 7;
        unsigned S = (insn >> 12) & 1;
        uint64_t idx;
        if (option == 2) idx = (uint32_t)c->x[rm];                       /* UXTW */
        else if (option == 6) idx = (uint64_t)(int64_t)(int32_t)c->x[rm]; /* SXTW */
        else if (option == 3 || option == 7) idx = c->x[rm];              /* LSL / SXTX */
        else idx = (uint32_t)c->x[rm];
        if (S) idx <<= size;
        uint64_t addr = rreg(c, (int)rn) + idx;
        if (opc) {
            zr_write(c, (int)rd, extend_loaded(ld(addr, size), size, opc, is64));
        } else {
            st(addr, zr_read(c, (int)rd), size);
        }
        c->pc = next;
        return -1;
    }

    /* FP/SIMD 的 unsigned offset（ldr s0,[x8,#0xe8] / ldr d0,[x8,#0xf0]） */
    if ((insn & 0x3b000000u) == 0x39000000u && ((insn >> 26) & 1)) {
        unsigned sz = 1u << ((insn >> 30) & 3);
        int load = (int)((insn >> 22) & 1);
        uint64_t addr = rreg(c, (int)rn) + (uint64_t)((insn >> 10) & 0xfff) * sz;
        if (load) c->v[rd] = ld(addr, sz) & (sz == 8 ? ~0ull : 0xffffffffull);
        else st(addr, c->v[rd], sz);
        c->pc = next;
        return -1;
    }

    /* LDR / STR 无偏移（unsigned offset） */
    if ((insn & 0x3b000000) == 0x39000000) {
        unsigned size = 1u << ((insn >> 30) & 3);
        unsigned opc = (insn >> 22) & 3;
        uint64_t addr = rreg(c, (int)rn) + (uint64_t)((insn >> 10) & 0xfff) * size;
        if (g_trace && (addr == 0x3ffeef0ull || addr > 0x100000000ull)) fprintf(stderr, "  [uoff] rn=%u addr=%llx size=%u opc=%u\n", rn, (unsigned long long)addr, size, opc);
        if (opc) {
            zr_write(c, (int)rd, extend_loaded(ld(addr, size), size, opc, is64));
        } else {
            st(addr, zr_read(c, (int)rd), size);
        }
        c->pc = next;
        return -1;
    }

    /* LDP / STP：整数与 FP/SIMD 统一处理（offset / post-index / pre-index）
     * idx = bits[25:23]：1=post-index 2=offset 3=pre-index；L=bit22；V=bit26。 */
    if ((insn & 0x3a000000u) == 0x28000000u) {
        unsigned idx = (insn >> 23) & 7;
        if (idx == 1 || idx == 2 || idx == 3) {
            int isvec = (int)((insn >> 26) & 1);
            unsigned sz = isvec ? (4u << ((insn >> 30) & 3)) : (((insn >> 31) & 1) ? 8u : 4u);
            int load = (int)((insn >> 22) & 1);
            int64_t off = sx((insn >> 15) & 0x7f, 7) * (int64_t)sz;
            uint64_t base = rreg(c, (int)rn);
            uint64_t addr = (idx == 1) ? base : base + (uint64_t)off;
            uint32_t rt2 = (insn >> 10) & 31;
            if (isvec) {
                if (load) { c->v[rd] = ld(addr, sz); c->v[rt2] = ld(addr + sz, sz); }
                else      { st(addr, c->v[rd], sz); st(addr + sz, c->v[rt2], sz); }
            } else {
                if (load) { c->x[rd] = ld(addr, sz); c->x[rt2] = ld(addr + sz, sz); }
                else      { st(addr, zr_read(c, (int)rd), sz); st(addr + sz, zr_read(c, (int)rt2), sz); }
            }
            if (idx == 1 || idx == 3) wreg(c, (int)rn, base + (uint64_t)off);
            c->pc = next;
            return -1;
        }
    }

    /* FP/SIMD 的 LDR 字面量（ldr s0, =0.0001984 这类常量装载走这里） */
    if ((insn & 0x3b000000u) == 0x18000000u && ((insn >> 26) & 1)) {
        unsigned sz = 1u << ((insn >> 30) & 3);
        uint64_t addr = c->pc + (uint64_t)(sx((insn >> 5) & 0x7ffff, 19) << 2);
        c->v[rd] = ld(addr, sz) & (sz == 8 ? ~0ull : 0xffffffffull);
        c->pc = next;
        return -1;
    }

    /* LDR 字面量（相对 PC） */
    if ((insn & 0x3b000000) == 0x18000000) {
        unsigned size = 4u << ((insn >> 30) & 1);
        uint64_t addr = c->pc + (uint64_t)(sx((insn >> 5) & 0x7ffff, 19) << 2);
        c->x[rd] = ld(addr, size);
        c->pc = next;
        return -1;
    }


    /* ================= 浮点标量（FP/SIMD 的标量子集） =================
     * 客机要用 float/double 就必须有这一层：整数寄存器 file 之外再来 32 个 V 寄存器，
     * 单精度存低 32 位、双精度存低 64 位（不做向量/SIMD 打包，那是下一步）。
     * 覆盖编译器最常生成的那批：FMOV/FABS/FNEG/FSQRT、FADD/FSUB/FMUL/FDIV、
     * FMAX/FMIN、FCMP/FCMPE、FP↔通用寄存器、SCVTF/UCVTF/FCVTZS/FCVTZU。
     */
    {
        /* 单/双精度由 bit22 决定：0=S，1=D */
        int is_d = (int)((insn >> 22) & 1);

        /* FP ↔ 通用寄存器（FMOV）：W←S / X←D / S←W / D←X */
        if ((insn & 0xfffffc00u) == 0x1e260000u || (insn & 0xfffffc00u) == 0x9e660000u) {
            uint64_t raw = c->v[rn];
            c->x[rd] = (insn & 0x80000000u) ? raw : (uint32_t)raw;
            c->pc = next;
            return -1;
        }
        if ((insn & 0xfffffc00u) == 0x1e270000u || (insn & 0xfffffc00u) == 0x9e670000u) {
            uint64_t src = c->x[rn];
            c->v[rd] = (insn & 0x80000000u) ? src : (uint32_t)src;
            c->pc = next;
            return -1;
        }

        /* FMOV 立即数：fmov s7, #1.0 这类常量装载（VFPExpandImm 展开） */
        if ((insn & 0xffe01c00u) == 0x1e201000u) {
            uint32_t imm8 = (insn >> 13) & 0xff;
            uint32_t b = (imm8 >> 6) & 1, sg = (imm8 >> 7) & 1;
            if (is_d) {
                uint64_t bits = ((uint64_t)sg << 63) | ((uint64_t)(b ? 0 : 1) << 62) |
                                ((uint64_t)(b ? 0xffu : 0u) << 54) | ((uint64_t)(imm8 & 0x3f) << 48);
                c->v[rd] = bits;
            } else {
                uint32_t bits = (sg << 31) | ((b ? 0u : 1u) << 30) | ((b ? 0x1fu : 0u) << 25) |
                                ((imm8 & 0x3fu) << 19);
                c->v[rd] = bits;
            }
            c->pc = next;
            return -1;
        }

        /* MOVI（标量）：编译器用它清零/铺常量，movi d17, #0 就是 v17 = 0 */
        if ((insn & 0x5f00fc00u) == 0x0f00e400u) {
            uint32_t imm8 = (insn >> 11) & 0xff, cmode = (insn >> 12) & 0xf;
            uint64_t v = 0;
            if (imm8 == 0) v = 0;
            else if (cmode == 0xe) {
                uint64_t by = imm8;
                v = by | (by << 8) | (by << 16) | (by << 24) | (by << 32) | (by << 40) | (by << 48) | (by << 56);
            } else goto fp_unknown;
            c->v[rd] = v;
            c->pc = next;
            return -1;
        }

        /* 三源融合乘加：FMADD/FMSUB/FNMADD/FNMSUB（Sd = ±Sa ± Sn*Sm）
         * 编译器把 a*b+c 直接合成一条，C 语言的浮点循环几乎必出。 */
        if ((insn & 0x5f000000u) == 0x1f000000u) {
            uint32_t ra = (insn >> 10) & 31;
            /* 实测（fmadd/fmsub 汇编对拍）：bit15=1 → 减法形式，bit21=1 → 累加项与乘积都取反 */
            int sub = (int)((insn >> 15) & 1);
            int neg = (int)((insn >> 21) & 1);
            if (is_d) {
                double n = fp_d(c->v[rn]), m = fp_d(c->v[rm]), a = fp_d(c->v[ra]);
                double p = n * m;
                if (neg) { a = -a; p = -p; }
                c->v[rd] = fp_d_bits(sub ? (a - p) : (a + p));
            } else {
                float n = fp_f(c->v[rn]), m = fp_f(c->v[rm]), a = fp_f(c->v[ra]);
                float p = n * m;
                if (neg) { a = -a; p = -p; }
                c->v[rd] = fp_f_bits(sub ? (a - p) : (a + p));
            }
            c->pc = next;
            return -1;
        }

        /* 双源：FMUL/FDIV/FADD/FSUB/FMAX/FMIN/FMAXNM/FMINNM（opcode = bits[15:12]） */
        if ((insn & 0x5f200c00u) == 0x1e200800u) {
            uint32_t op = (insn >> 12) & 0xf;
            if (is_d) {
                double a = fp_d(c->v[rn]), b = fp_d(c->v[rm]), r = 0;
                switch (op) {
                case 0x0: r = a * b; break;
                case 0x1: r = a / b; break;
                case 0x2: r = a + b; break;
                case 0x3: r = a - b; break;
                case 0x4: case 0x6: r = (a > b) ? a : b; break;
                case 0x5: case 0x7: r = (a < b) ? a : b; break;
                case 0x8: r = -(a * b); break;                 /* FNMUL */
                default: goto fp_unknown;
                }
                c->v[rd] = fp_d_bits(r);
            } else {
                float a = fp_f(c->v[rn]), b = fp_f(c->v[rm]), r = 0;
                switch (op) {
                case 0x0: r = a * b; break;
                case 0x1: r = a / b; break;
                case 0x2: r = a + b; break;
                case 0x3: r = a - b; break;
                case 0x4: case 0x6: r = (a > b) ? a : b; break;
                case 0x5: case 0x7: r = (a < b) ? a : b; break;
                case 0x8: r = -(a * b); break;                 /* FNMUL */
                default: goto fp_unknown;
                }
                c->v[rd] = fp_f_bits(r);
            }
            c->pc = next;
            return -1;
        }

        /* 比较：FCMP / FCMPE（bits[11:10] = 00），结果写 NZCV */
        if ((insn & 0x5f20fc00u) == 0x1e202000u) {
            int zero_form = (int)((insn >> 3) & 1);      /* 1 = 与 0.0 比较 */
            uint32_t nzcv;
            if (is_d) {
                double a = fp_d(c->v[rn]), b = zero_form ? 0.0 : fp_d(c->v[rm]);
                nzcv = fp_cmp_flags(a < b, a == b, a > b, a != a || b != b);
            } else {
                float a = fp_f(c->v[rn]), b = zero_form ? 0.0f : fp_f(c->v[rm]);
                nzcv = fp_cmp_flags(a < b, a == b, a > b, a != a || b != b);
            }
            c->nzcv = nzcv;
            c->pc = next;
            return -1;
        }

        /* 单源：FMOV/FABS/FNEG/FSQRT（opcode = bits[20:15]） */
        if ((insn & 0x5f200000u) == 0x1e200000u && ((insn >> 10) & 0x1fu) == 0x10u) {
            uint32_t op = (insn >> 15) & 0x3f;
            if (op > 3) goto fp_unknown;
            if (op == 0x00) {                            /* FMOV 寄存器 */
                c->v[rd] = is_d ? c->v[rn] : (uint32_t)c->v[rn];
            } else if (op == 0x01) {                     /* FABS */
                c->v[rd] = is_d ? (fp_d_bits(fabs(fp_d(c->v[rn]))))
                                : fp_f_bits(fabsf(fp_f(c->v[rn])));
            } else if (op == 0x02) {                     /* FNEG */
                c->v[rd] = is_d ? (fp_d_bits(-fp_d(c->v[rn])))
                                : fp_f_bits(-fp_f(c->v[rn]));
            } else if (op == 0x03) {                     /* FSQRT */
                c->v[rd] = is_d ? fp_d_bits(sqrt(fp_d(c->v[rn])))
                                : fp_f_bits(sqrtf(fp_f(c->v[rn])));
            } else {
                goto fp_unknown;
            }
            c->pc = next;
            return -1;
        }

        /* 整型 ↔ 浮点：SCVTF / UCVTF / FCVTZS / FCVTZU（opcode = bits[20:16]） */
        if ((insn & 0x5f3ffc00u) == 0x1e220000u) {
            uint32_t op = (insn >> 16) & 0x1f;
            int to64 = (int)((insn >> 31) & 1);          /* 源/目标的整数宽度 */
            if (op == 0x02 || op == 0x03) {              /* SCVTF / UCVTF */
                if (to64) {
                    double d = (op == 0x02) ? (double)(int64_t)c->x[rn] : (double)(uint64_t)c->x[rn];
                    c->v[rd] = is_d ? fp_d_bits(d) : fp_f_bits((float)d);
                } else {
                    int32_t s = (int32_t)c->x[rn];
                    float f = (op == 0x02) ? (float)s : (float)(uint32_t)c->x[rn];
                    c->v[rd] = is_d ? fp_d_bits((double)f) : fp_f_bits(f);
                    if (g_trace) fprintf(stderr, "  [scvtf] rn=%u=%llx -> v%u=%llx (is_d=%d)\n",
                                         rn, (unsigned long long)c->x[rn], rd,
                                         (unsigned long long)c->v[rd], is_d);
                }
                c->pc = next;
                return -1;
            }
        }

        /* SCVTF / UCVTF 的 FP 源形式（scvtf s1, s0：Sn 里放的是 32 位整数） */
        if ((insn & 0x5f3ffc00u) == 0x5e21d800u) {
            int32_t iv = (int32_t)(uint32_t)c->v[rn];
            c->v[rd] = is_d ? fp_d_bits((double)iv) : fp_f_bits((float)iv);
            c->pc = next;
            return -1;
        }
        if ((insn & 0x5f3ffc00u) == 0x7e21d800u) {
            uint32_t iv = (uint32_t)c->v[rn];
            c->v[rd] = is_d ? fp_d_bits((double)iv) : fp_f_bits((float)iv);
            c->pc = next;
            return -1;
        }

        /* FCVTZS / FCVTZU：浮点 → 整型（朝零截断，opcode 0x18/0x19） */
        if ((insn & 0x5f3ffc00u) == 0x1e380000u) {
            uint32_t op = (insn >> 16) & 0x1f;
            int to64 = (int)((insn >> 31) & 1);
            if (op == 0x18 || op == 0x19) {
                int64_t iv;
                if (is_d) {
                    double d = fp_d(c->v[rn]);
                    iv = (op == 0x18) ? (int64_t)d : (int64_t)(uint64_t)d;
                } else {
                    float f = fp_f(c->v[rn]);
                    iv = (op == 0x18) ? (int64_t)f : (int64_t)(uint64_t)f;
                }
                c->x[rd] = to64 ? (uint64_t)iv : (uint32_t)iv;
                c->pc = next;
                return -1;
            }
        }

    }
fp_unknown:;

    fprintf(stderr, "venus: 未实现指令 %08x @ pc=%llx\n", insn, (unsigned long long)c->pc);
    return 126;
}

/* ---- 设备树（FDT）生成：给 Linux / Android 内核的最小可用描述 ---- */
static uint8_t *fdt_p;      /* 结构块游标 */
static uint8_t *fdt_str;    /* 字符串块游标 */
static uint8_t *fdt_str_base;

static void fdt_be32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);  p[3] = (uint8_t)v;
}
static void fdt_be64(uint8_t *p, uint64_t v)
{
    fdt_be32(p, (uint32_t)(v >> 32));
    fdt_be32(p + 4, (uint32_t)v);
}
static void fdt_tok(uint32_t t)
{
    fdt_be32(fdt_p, t);
    fdt_p += 4;
}
static void fdt_align(void)
{
    while (((uintptr_t)fdt_p) & 3) *fdt_p++ = 0;
}
static void fdt_str_add(const char *n)
{
    memcpy(fdt_str, n, strlen(n) + 1);
    fdt_str += strlen(n) + 1;
}
static uint32_t fdt_str_off(const char *n)
{
    /* 简单线性查找；树很小，够用 */
    for (uint8_t *q = fdt_str_base; q < fdt_str; q += strlen((char *)q) + 1)
        if (!strcmp((char *)q, n)) return (uint32_t)(q - fdt_str_base);
    fdt_str_add(n);
    return (uint32_t)(fdt_str - strlen(n) - 1 - fdt_str_base);
}
static void fdt_begin(const char *name)
{
    fdt_tok(1);
    size_t n = strlen(name) + 1;
    memcpy(fdt_p, name, n);
    fdt_p += n;
    fdt_align();
}
static void fdt_end(void) { fdt_tok(2); }
static void fdt_prop_raw(const char *name, const void *v, uint32_t len)
{
    fdt_tok(3);
    fdt_be32(fdt_p, len); fdt_p += 4;
    fdt_be32(fdt_p, fdt_str_off(name)); fdt_p += 4;
    if (len) memcpy(fdt_p, v, len);
    fdt_p += len;
    fdt_align();
}
static void fdt_prop_u32(const char *name, uint32_t v)
{
    uint8_t b[4];
    fdt_be32(b, v);
    fdt_prop_raw(name, b, 4);
}
static void fdt_prop_str(const char *name, const char *v)
{
    fdt_prop_raw(name, v, (uint32_t)strlen(v) + 1);
}
static void fdt_prop_cells(const char *name, const uint32_t *v, uint32_t n)
{
    uint8_t b[64];
    for (uint32_t i = 0; i < n; i++) fdt_be32(b + i * 4, v[i]);
    fdt_prop_raw(name, b, n * 4);
}

/* 在 g_ram 尾部生成 DTB，返回它的客机物理地址；失败返回 0。 */
static uint64_t build_fdt(uint64_t ramsize)
{
    uint64_t addr = (GUEST_BASE + ramsize - 0x20000) & ~0xfffull;
    uint8_t *buf = g2h(addr, 0x10000);
    if (!buf) return 0;
    memset(buf, 0, 0x10000);

    uint8_t *p = buf + 0x28;                 /* 头部 40 字节 + 保留区 16 字节 */
    /* mem reserve map：两项 8 字节全零 */
    fdt_be64(p, 0); fdt_be64(p + 8, 0);
    p += 16;

    uint8_t *struct_start = p;
    fdt_p = p;
    uint8_t *str_start = buf + 0x8000;
    fdt_str_base = fdt_str = str_start;

    fdt_begin("");
    fdt_prop_u32("#address-cells", 2);
    fdt_prop_u32("#size-cells", 2);
    fdt_prop_str("compatible", "venus,vm");
    fdt_prop_str("model", "Venus Virtual Machine");

    fdt_begin("chosen");
    fdt_prop_str("bootargs", "console=ttyAMA0 earlycon=pl011,0x09000000 root=/dev/ram0 rw");
    fdt_end();

    fdt_begin("memory@0");
    fdt_prop_str("device_type", "memory");
    {
        uint8_t reg[32];
        fdt_be64(reg, 0);
        fdt_be64(reg + 8, ramsize);
        fdt_prop_raw("reg", reg, 16);
    }
    fdt_end();

    fdt_begin("cpus");
    fdt_prop_u32("#address-cells", 1);
    fdt_prop_u32("#size-cells", 0);
    fdt_begin("cpu@0");
    fdt_prop_str("device_type", "cpu");
    fdt_prop_str("compatible", "arm,cortex-a53");
    fdt_prop_u32("reg", 0);
    fdt_end();
    fdt_end();

    fdt_begin("timer");
    fdt_prop_str("compatible", "arm,armv8-timer");
    {
        uint32_t irq[12] = { 1, 13, 4, 1, 14, 4, 1, 11, 4, 1, 10, 4 };
        fdt_prop_cells("interrupts", irq, 12);
    }
    fdt_end();

    fdt_begin("intc@8000000");
    fdt_prop_str("compatible", "arm,cortex-a15-gic");
    {
        uint32_t reg[16] = { 0, 0x08000000, 0, 0x1000,
                             0, 0x08010000, 0, 0x1000,
                             0, 0x08020000, 0, 0x2000,
                             0, 0x08040000, 0, 0x2000 };
        fdt_prop_cells("reg", reg, 16);
    }
    fdt_prop_raw("interrupt-controller", NULL, 0);
    fdt_prop_u32("#interrupt-cells", 3);
    fdt_end();

    fdt_begin("uart@9000000");
    fdt_prop_str("compatible", "arm,pl011");
    {
        uint32_t reg[4] = { 0, 0x09000000, 0, 0x1000 };
        fdt_prop_cells("reg", reg, 4);
    }
    fdt_prop_cells("interrupts", (uint32_t[]){ 0, 1, 4 }, 3);
    fdt_end();

    fdt_begin("virtio_mmio@a000000");
    fdt_prop_str("compatible", "virtio,mmio");
    {
        uint32_t reg[4] = { 0, 0x0A000000, 0, 0xA00 };   /* 5 个 mmio 槽 */
        fdt_prop_cells("reg", reg, 4);
    }
    fdt_end();

    fdt_end();                                /* 根节点结束 */
    fdt_tok(9);                               /* FDT_END */

    uint32_t struct_size = (uint32_t)(fdt_p - struct_start);
    uint32_t str_size = (uint32_t)(fdt_str - str_start);
    uint32_t total = 0x8000 + str_size;

    fdt_be32(buf + 0x00, 0xd00dfeed);
    fdt_be32(buf + 0x04, total);
    fdt_be32(buf + 0x08, (uint32_t)(struct_start - buf));
    fdt_be32(buf + 0x0c, (uint32_t)(str_start - buf));
    fdt_be32(buf + 0x10, 0x28);
    fdt_be32(buf + 0x14, 17);
    fdt_be32(buf + 0x18, 16);
    fdt_be32(buf + 0x1c, 0);
    fdt_be32(buf + 0x20, str_size);
    fdt_be32(buf + 0x24, struct_size);
    return addr;
}

/* ---- Linux arm64 Image 装载 ---- */

static uint64_t load_elf(const uint8_t *buf, size_t len)
{
    if (len < sizeof(Elf64_Ehdr)) die("文件太小");
    if (memcmp(buf, "\177ELF", 4) != 0) die("不是 ELF");
    if (buf[4] != 2) die("不是 64 位 ELF");
    if (buf[5] != 1) die("不是小端 ELF");
    uint16_t machine;
    memcpy(&machine, buf + 18, 2);
    if (machine != 183) die("不是 aarch64");

    uint64_t entry;
    memcpy(&entry, buf + 24, 8);
    uint64_t phoff;
    memcpy(&phoff, buf + 32, 8);
    uint16_t phentsize, phnum;
    memcpy(&phentsize, buf + 54, 2);
    memcpy(&phnum, buf + 56, 2);

    for (uint16_t i = 0; i < phnum; i++) {
        const uint8_t *ph = buf + phoff + (size_t)i * phentsize;
        uint32_t type;
        memcpy(&type, ph, 4);
        if (type != 1) continue; /* PT_LOAD */
        uint64_t off, vaddr, filesz, memsz;
        memcpy(&off, ph + 8, 8);
        memcpy(&vaddr, ph + 16, 8);
        memcpy(&filesz, ph + 32, 8);
        memcpy(&memsz, ph + 40, 8);
        uint8_t *dst = g2h(vaddr, memsz);
        if (!dst) die("段超出客机内存");
        if (off + filesz > len) die("段超出文件尾（镜像可能只下载了一半）");
        memcpy(dst, buf + off, filesz);
        memset(dst + filesz, 0, memsz - filesz);
    }
    return entry;
}

/* 解析 arm64 Image 头（magic "ARM\x64" @0x38），按 text_offset 装载。 */
static uint64_t load_image(const uint8_t *buf, size_t len)
{
    if (len < 0x40) die("Image 太小");
    uint32_t magic;
    memcpy(&magic, buf + 0x38, 4);
    if (magic != 0x644d5241) die("不是 arm64 Image（缺少 ARM\x64 魔数）");
    uint64_t text_offset, image_size;
    memcpy(&text_offset, buf + 0x08, 8);
    memcpy(&image_size, buf + 0x10, 8);
    if (text_offset == 0) text_offset = 0x80000;
    uint64_t load = GUEST_BASE + text_offset;
    if (load + len > GUEST_BASE + g_size) die("Image 超出客机内存");
    uint8_t *dst = g2h(load, len);
    if (!dst) die("Image 装载失败");
    memcpy(dst, buf, len);
    if (image_size && image_size > len)
        memset(dst + len, 0, (size_t)(image_size - len < g_size ? image_size - len : 0));
    return load;
}

/* ---- 入口 ---- */

/* ---- KVM 探测：整机线（GSI/内核镜像）在有 root 的真机上走硬件虚拟化 ----
 * 这里只做能力握手（API 版本 + 建 VM + 建内存槽 + 建 vCPU），拿到句柄才认为可用；
 * 本机是解释执行后端，探测结果仅用于告诉用户/上层"换成 KVM 后端"这条路通不通。 */
static int kvm_probe(char *out, size_t n)
{
#if defined(__linux__) && defined(KVM_GET_API_VERSION)
    int fd = open("/dev/kvm", O_RDWR | O_CLOEXEC);
    if (fd < 0) { snprintf(out, n, "不可用：/dev/kvm 打不开（%s）", strerror(errno)); return -1; }
    int ver = ioctl(fd, KVM_GET_API_VERSION, 0);
    if (ver < 0) { snprintf(out, n, "不可用：GET_API_VERSION 失败（%s）", strerror(errno)); close(fd); return -1; }
    int vm = ioctl(fd, KVM_CREATE_VM, 0);
    if (vm < 0) { snprintf(out, n, "API r%d，但 CREATE_VM 失败（%s）", ver, strerror(errno)); close(fd); return -1; }
    struct kvm_userspace_memory_region mem = {0};
    mem.slot = 0; mem.guest_phys_addr = 0x40000000ULL; mem.memory_size = 0x02000000ULL;
    void *ram = calloc(1, 0x02000000ULL);
    int mem_ok = ram && ioctl(vm, KVM_SET_USER_MEMORY_REGION, &mem) == 0;
    int vcpufd = ioctl(vm, KVM_CREATE_VCPU, 0);
    snprintf(out, n, "可用：API r%d · CREATE_VM ok · 内存槽 %s · vCPU %s",
             ver, mem_ok ? "ok" : "失败", vcpufd >= 0 ? "ok" : "失败");
    if (vcpufd >= 0) close(vcpufd);
    if (ram) free(ram);
    close(vm); close(fd);
    return 0;
#else
    snprintf(out, n, "不可用：本平台无 KVM 头文件");
    return -1;
#endif
}

int main(int argc, char **argv)
{
    const char *kernel = NULL, *elf = NULL, *dtb_path = NULL, *disk = NULL;
    uint64_t mem_mb = 64;
    int vnc_port = 0;
    int gpu_w = 640, gpu_h = 360;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--kernel") && i + 1 < argc) kernel = argv[++i];
        else if (!strcmp(argv[i], "--dtb") && i + 1 < argc) dtb_path = argv[++i];
        else if (!strcmp(argv[i], "--disk") && i + 1 < argc) disk = argv[++i];
        else if (!strcmp(argv[i], "--mem") && i + 1 < argc) mem_mb = strtoull(argv[++i], NULL, 10);
        else if (!strcmp(argv[i], "--vnc") && i + 1 < argc) vnc_port = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--gpu") && i + 1 < argc) sscanf(argv[++i], "%dx%d", &gpu_w, &gpu_h);
        else if (!strcmp(argv[i], "--trace")) g_trace = 1;
        else if (!strcmp(argv[i], "--kvm-probe")) { char b[256]; kvm_probe(b, sizeof b); printf("KVM %s\n", b); return 0; }
        else elf = argv[i];
    }
    if (!kernel && !elf) {
        fprintf(stderr, "用法: venus <guest.elf> [--trace]\n"
                        "      venus --kernel Image [--dtb file.dtb] [--disk raw.img] [--mem 512]\n");
        return 2;
    }

    g_size = (size_t)(mem_mb << 20);
    if (g_size < (8u << 20)) g_size = 8u << 20;
    g_ram = calloc(1, g_size);
    if (!g_ram) die("分配客机内存失败");
    g_base = GUEST_BASE;

    cpu_t cpu;
    memset(&cpu, 0, sizeof(cpu));
    g_cpu = &cpu;

    g_vdev[0].dev_id = VIRTIO_ID_CONSOLE;
    g_vdev[1].dev_id = VIRTIO_ID_BLK;
    g_vdev[2].dev_id = VIRTIO_ID_NET;
    g_vdev[3].dev_id = VIRTIO_ID_CONSOLE;
    g_vdev[4].dev_id = VIRTIO_ID_GPU;
    g_disk_fd = -1;

    /* Aurora：客户机一上电就有一块可扫描输出的画面，VNC 不会是一片黑 */
    if (gpu_w < 64) gpu_w = 64;
    if (gpu_h < 64) gpu_h = 64;
    if (gpu_w > 4096) gpu_w = 4096;
    if (gpu_h > 4096) gpu_h = 4096;
    g_fb = asurf_new(gpu_w, gpu_h);
    if (g_fb) {
        a_gradient(g_fb, 0, 0, gpu_w, gpu_h, 0xff12203a, 0xff05070d);
        a_fill_round(g_fb, gpu_w / 12, gpu_h / 6, gpu_w - gpu_w / 6, gpu_h / 3, 24, 0x33ffffffu);
        a_circle(g_fb, gpu_w / 6, gpu_h / 3, gpu_h / 10, 0xff3ea0ff);
        a_line(g_fb, gpu_w / 4, gpu_h / 2, gpu_w * 3 / 4, gpu_h / 2, 0x66ffffffu);
    }
    if (vnc_port > 0) {
        g_vnc = vnc_start(vnc_port, g_fb);
        if (!g_vnc)
            fprintf(stderr, "venus: VNC 起不来（%s）\n", vnc_last_error());
        else
            fprintf(stderr, "venus: Aurora VNC 127.0.0.1:%d（%dx%d）\n", vnc_port, gpu_w, gpu_h);
    }
    if (disk) {
        g_disk_fd = open(disk, O_RDWR);
        if (g_disk_fd < 0) g_disk_fd = open(disk, O_RDONLY);
        if (g_disk_fd < 0) fprintf(stderr, "venus: 打不开磁盘镜像 %s\n", disk);
    }

    if (kernel) {
        /* 整机路径：Image + DTB，MMU 关、EL1、DAIF 全屏蔽 */
        FILE *f = fopen(kernel, "rb");
        if (!f) { perror("open kernel"); return 2; }
        fseek(f, 0, SEEK_END);
        long n = ftell(f);
        fseek(f, 0, SEEK_SET);
        if (n <= 0) { fprintf(stderr, "venus: 内核为空\n"); return 2; }
        uint8_t *buf = malloc((size_t)n);
        if (fread(buf, 1, (size_t)n, f) != (size_t)n) { fprintf(stderr, "venus: 内核读取不完整\n"); return 2; }
        fclose(f);
        uint64_t entry = load_image(buf, (size_t)n);
        free(buf);

        uint64_t dtb = 0;
        if (dtb_path) {
            FILE *d = fopen(dtb_path, "rb");
            if (d) {
                fseek(d, 0, SEEK_END);
                long dn = ftell(d);
                fseek(d, 0, SEEK_SET);
                dtb = (GUEST_BASE + g_size - 0x40000) & ~0xfffull;
                uint8_t *dp = g2h(dtb, (uint64_t)dn);
                if (dp && fread(dp, 1, (size_t)dn, d) == (size_t)dn) {
                    /* 用自带 dtb */
                } else {
                    dtb = 0;
                }
                fclose(d);
            }
        }
        if (!dtb) dtb = build_fdt(g_size);
        if (getenv("VENUS_DEBUG") && dtb) {
            uint8_t *d = g2h(dtb, 8);
            fprintf(stderr, "venus: fdt head %02x %02x %02x %02x\n", d[0], d[1], d[2], d[3]);
        }
        if (!dtb) die("DTB 生成失败");

        cpu.pc = entry;
        cpu.x[0] = dtb;                 /* arm64 引导协议：x0 = DTB 物理地址 */
        cpu.el = 1;
        cpu.daif = 0x3c0;
        cpu.sp = GUEST_BASE + g_size - 0x1000;
        cpu.sp_el1 = cpu.sp;
        cpu.sp_el0 = cpu.sp;
        fprintf(stderr, "venus: Image 装载于 0x%llx，DTB @0x%llx，内存 %llu MB\n",
                (unsigned long long)entry, (unsigned long long)dtb,
                (unsigned long long)(g_size >> 20));
    } else {
        FILE *f = fopen(elf, "rb");
        if (!f) { perror("open"); return 2; }
        fseek(f, 0, SEEK_END);
        long n = ftell(f);
        fseek(f, 0, SEEK_SET);
        if (n <= 0) { fprintf(stderr, "venus: 空文件（可能只下载了一半）\n"); return 2; }
        uint8_t *buf = malloc((size_t)n);
        if (fread(buf, 1, (size_t)n, f) != (size_t)n) { fprintf(stderr, "venus: 读文件不完整\n"); return 2; }
        fclose(f);
        cpu.pc = load_elf(buf, (size_t)n);
        free(buf);
        cpu.el = 1;
        cpu.sp = GUEST_BASE + g_size - 0x1000;
        cpu.sp_el1 = cpu.sp;
        cpu.sp_el0 = cpu.sp;
    }

    uint64_t next_pump = 0;
    for (;;) {
        if (cpu.pc == 0) return (int)cpu.x[0];
        {
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            uint64_t now_ms = (uint64_t)ts.tv_sec * 1000 + (uint64_t)ts.tv_nsec / 1000000;
            if (g_vnc && now_ms >= next_pump) {
                next_pump = now_ms + 16;
                vnc_pump(g_vnc, 0);
            }
        }
        if (setjmp(g_fault)) {
            uint64_t vec = cpu.vbar & ~0x7ffull;
            uint64_t spsr = ((uint64_t)cpu.nzcv << 28) | 0x5;
            cpu.elr = cpu.pc;
            cpu.spsr = spsr;
            cpu.el = 1;
            if (vec == 0) {
                fprintf(stderr, "venus: 客机访存故障 @ far=%llx esr=%llx pc=%llx insn=%08x（未设置 VBAR_EL1）\n",
                        (unsigned long long)cpu.far, (unsigned long long)cpu.esr,
                        (unsigned long long)cpu.pc, g_cur_insn);
                return 128;
            }
            cpu.pc = vec + 0x200;
            continue;
        }
        if ((cpu.cntp_ctl & 1) && now_cntp() >= cpu.cntp_cval) {
            cpu.cntp_ctl = (cpu.cntp_ctl & ~1u) | 4u;
            if (cpu.irq_enabled & (1u << TIMER_IRQ)) cpu.irq_pending |= 1u << TIMER_IRQ;
        }
        if (cpu.vbar && (cpu.irq_pending & cpu.irq_enabled) && !(cpu.daif & 0x80)) {
            take_exception(&cpu, cpu.el == 0, EX_IRQ, cpu.pc, 0, 0);
        }
        cpu.x[31] = 0;
        int rc = step(&cpu);
        if (rc >= 0) return rc;
    }
}
