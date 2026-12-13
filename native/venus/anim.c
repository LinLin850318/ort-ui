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

    u32 fence = 0;
    for (int fr = 0; fr < 24; fr++) {
        volatile u32 *mb = (volatile u32 *)(BUFS + (u64)fr % 8 * SLOT * 3);
        volatile u32 *cb = (volatile u32 *)(BUFS + (u64)fr % 8 * SLOT * 3 + SLOT);
        volatile u32 *db = (volatile u32 *)(BUFS + (u64)fr % 8 * SLOT * 3 + SLOT * 2);

        /* CLEAR：深蓝底 + 深度 1.0 */
        build_hdr(mb, 0x3D01, ++fence);
        mb[6] = 0xff101a26u;
        mb[7] = 0x7f800000u;        /* 1.0f 的位模式，深度 */
        submit(mb, 32, fence);

        /* SET_MVP：16 个 float（已经是位模式） */
        build_hdr(mb, 0x3D02, ++fence);
        copy_bytes(mb + 6, g_mvp[fr], 16);
        submit(mb, 24 + 64, fence);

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