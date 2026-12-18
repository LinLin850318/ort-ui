/* SPDX-License-Identifier: GPL-3.0-or-later */
/* Venus 客机图形演示系统（裸机 aarch64，无 OS）
 *
 * 这是一台"系统包"：从复位向量开始跑，自己初始化 virtio-gpu 控制队列，
 * 每帧提交 CLEAR / SET_MVP / DRAW 三条命令，Venus 引擎执行并合成扫描输出。
 * 不依赖任何库，不用浮点指令（矩阵和顶点在 g_mvp / g_vert 里已经是位模式）。
 */
#include "anim_data.h"

typedef unsigned char u8;
typedef unsigned int u32;
typedef unsigned long long u64;

#define UART   0x09000000UL
#define GPU    0x0A000800UL      /* virtio 槽 4 */
#define DESC   0x03000000UL
#define AVAIL  0x03010000UL
#define USED   0x03020000UL
#define BUFS   0x03100000UL      /* 每帧三块 64KB 缓冲 */
#define TEXP   0x03200000UL      /* 64x64 RGBA 检查板纹理 */
#define SLOT   0x00010000UL

static inline void wr32(u64 a, u32 v) { *(volatile u32 *)a = v; }
static inline u32 rd32(u64 a) { return *(volatile u32 *)a; }
static inline void wr16(u64 a, u32 v) { *(volatile unsigned short *)a = (unsigned short)v; }
static inline u32 rd16(u64 a) { return *(volatile unsigned short *)a; }
static inline void wr64(u64 a, u64 v) { *(volatile u64 *)a = v; }

/* ---- 浮点：矩阵不再预烘焙，每帧实时算 cos/sin 做 Y 轴旋转 ----
 * 这一段同时是引擎的实验：它跑的全部是 FP 标量指令（fmul/fmsub/fcmp/fmov），
 * 引擎里没有 FPU 支持的话，第一帧就会崩。 */
typedef union { float f; u32 u; } fbits;

static float f2f(u32 b) { fbits v; v.u = b; return v.f; }
static u32 f2u(float f) { fbits v; v.f = f; return v.u; }

/* [-pi,pi] 上的 sin：x*(1 - x^2/6 + x^4/120 - x^6/5040)，误差 ~1e-6，够画动画 */
static float fsin(float x)
{
    while (x > 3.14159265f) x -= 6.28318531f;
    while (x < -3.14159265f) x += 6.28318531f;
    float x2 = x * x;
    float q = 1.0f / 5040.0f;
    q = 1.0f / 120.0f - x2 * q;
    q = 1.0f / 6.0f - x2 * q;
    return x * (1.0f - x2 * q);
}
static float fcos(float x) { return fsin(x + 1.57079633f); }

/* 列主序 4x4：out = a * b */
static void mmul(const float *a, const float *b, float *out)
{
    for (int c = 0; c < 4; c++)
        for (int r = 0; r < 4; r++) {
            float s = 0.0f;
            for (int k = 0; k < 4; k++) s += a[k * 4 + r] * b[c * 4 + k];
            out[c * 4 + r] = s;
        }
}

static void say(const char *s)
{
    for (; *s; s++) *(volatile u8 *)UART = (u8)*s;
}

/* 逐字节拷贝，避免编译器替我们生成 memset/memcpy 调用 */
static void copy_bytes(volatile u32 *dst, const u32 *src, int words)
{
    for (int i = 0; i < words; i++) dst[i] = src[i];
}

static void build_hdr(volatile u32 *p, u32 type, u32 fence)
{
    p[0] = type;
    p[1] = 1;                 /* flags: 要完成回调 */
    p[2] = fence;
    p[3] = 0;
    p[4] = 0;
    p[5] = 0;
}

static int submit(volatile u32 *buf, u32 bytes, u32 fence)
{
    u32 len = bytes;
    wr64(DESC + 0, BUFS + ((u64)((u64)buf - BUFS)));   /* addr */
    wr32(DESC + 8, len);
    wr32(DESC + 12, 0);
    wr32(DESC + 14, 0);
    u32 ai = rd16(AVAIL + 2);
    wr16(AVAIL + 4 + (ai & 7) * 2, 0);                  /* desc 0 */
    wr16(AVAIL + 2, ai + 1);
    wr32(GPU + 0x050, 0);                              /* notify */

    for (volatile int spin = 0; spin < 4000000; spin++)
        if (rd16(USED + 2) > fence) return 0;
    return 1;
}

void _start(void)
{
    say("VENUSGUEST boot\n");

    wr32(GPU + 0x070, 0);
    wr32(GPU + 0x070, 1);          /* ACKNOWLEDGE */
    wr32(GPU + 0x070, 3);          /* DRIVER */
    wr32(GPU + 0x038, 8);          /* QueueNum */
    wr64(GPU + 0x080, DESC);
    wr64(GPU + 0x090, AVAIL);
    wr64(GPU + 0x0A0, USED);
    wr32(GPU + 0x044, 1);          /* QueueReady */
    wr32(GPU + 0x070, 0x0B);       /* DRIVER_OK */

    say("gpu queue ready\n");

    /* 自造一张 64x64 的检查板贴图，走 SET_TEXTURE 交给引擎 -> 证明资源绑定链路是通的 */
    {
        volatile u8 *t = (volatile u8 *)TEXP;
        for (int y = 0; y < 64; y++)
            for (int x = 0; x < 64; x++) {
                int on = ((x >> 3) + (y >> 3)) & 1;
                volatile u8 *q = t + (y * 64 + x) * 4;
                q[0] = on ? 236 : 40;
                q[1] = on ? 208 : 44;
                q[2] = on ? 96 : 52;
                q[3] = 255;
            }
        volatile u32 *tb = (volatile u32 *)BUFS;      /* 借第 0 块缓冲发命令 */
        build_hdr(tb, 0x3D04, 0xFFFF0001u);
        tb[6] = TEXP & 0xFFFFFFFFu;
        tb[7] = 0;
        tb[8] = 64;
        tb[9] = 64;
        submit(tb, 40, 0xFFFF0001u);
        say("texture bound\n");
    }

    /* 基础 MVP 取第 0 帧（视图+透视），每帧再右乘一个实时旋转 */
    float base[16], rot[16], out[16];
    for (int i = 0; i < 16; i++) base[i] = f2f(g_mvp[0][i]);

    u32 fence = 0;
    for (int fr = 0; fr < 48; fr++) {
        volatile u32 *mb = (volatile u32 *)(BUFS + (u64)fr % 8 * SLOT * 3);
        volatile u32 *cb = (volatile u32 *)(BUFS + (u64)fr % 8 * SLOT * 3 + SLOT);
        volatile u32 *db = (volatile u32 *)(BUFS + (u64)fr % 8 * SLOT * 3 + SLOT * 2);

        /* CLEAR：深蓝底 + 深度 1.0 */
        build_hdr(mb, 0x3D01, ++fence);
        mb[6] = 0xff101a26u;
        mb[7] = 0x7f800000u;        /* 1.0f 的位模式，深度 */
        submit(mb, 32, fence);

        /* SET_MVP：实时算旋转矩阵（浮点）→ 位模式 */
        {
            float a = 0.13f * (float)fr;
            float c = fcos(a), sn = fsin(a);
            rot[0] = c;  rot[1] = 0;   rot[2] = -sn; rot[3] = 0;
            rot[4] = 0;  rot[5] = 1;   rot[6] = 0;   rot[7] = 0;
            rot[8] = sn; rot[9] = 0;   rot[10] = c;  rot[11] = 0;
            rot[12] = 0; rot[13] = 0;  rot[14] = 0;  rot[15] = 1;
            mmul(base, rot, out);
            u32 mvp[16];
            for (int i = 0; i < 16; i++) mvp[i] = f2u(out[i]);
            build_hdr(mb, 0x3D02, ++fence);
            copy_bytes(mb + 6, mvp, 16);
            submit(mb, 24 + 64, fence);
        }

        /* DRAW：36 顶点，每顶点 12 float */
        build_hdr(db, 0x3D05, ++fence);
        db[6] = 36;
        copy_bytes(db + 7, &g_vert[0][0], 36 * 12);
        submit(db, 28 + 36 * 48, fence);

        say("frame\n");
        (void)cb;
    }
    say("DONE\n");
    /* 退出：venus 在 EL1 上直接收 SVC，x0 = 退出码 */
    register u64 x0 __asm__("x0") = 0;
    register u64 x8 __asm__("x8") = 93;
    __asm__ volatile("svc #0" : : "r"(x0), "r"(x8) : "memory");
    for (;;) { }
}