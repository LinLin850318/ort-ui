/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 客机侧：virtio-gpu 控制队列 → 创建 64x64 资源 → 扫描输出 → flush。成功打 'G'。 */
typedef unsigned int u32;
typedef unsigned long long u64;

static inline void wr(u64 addr, u32 v) { *(volatile u32 *)(unsigned long)addr = v; }
static inline void wr64(u64 addr, u64 v) { *(volatile u64 *)(unsigned long)addr = v; }
static inline u32 rd(u64 addr) { return *(volatile u32 *)(unsigned long)addr; }

#define VIO 0x0A000800ull
#define DESC 0x3000000ull
#define AVAIL 0x3001000ull
#define USED 0x3002000ull
#define CMD 0x3010000ull
#define RESP 0x3020000ull
#define FB 0x400000ull

static void uart(char c) { *(volatile char *)(unsigned long)0x09000000 = c; }

static u32 used_idx;

static int send_cmd(u32 len)
{
    wr64(DESC + 0, CMD);
    wr(DESC + 8, len);
    wr(DESC + 12, 1);            /* NEXT */
    wr(DESC + 14, 1);
    wr64(DESC + 16, RESP);
    wr(DESC + 24, 256);
    wr(DESC + 28, 2);            /* DEVICE_WRITE */
    wr(DESC + 30, 0);

    u32 idx = *(volatile unsigned short *)(unsigned long)(AVAIL + 2);
    *(volatile unsigned short *)(unsigned long)(AVAIL + 4 + (idx & 7) * 2) = 0;
    *(volatile unsigned short *)(unsigned long)(AVAIL + 2) = (unsigned short)(idx + 1);
    wr(VIO + 0x50, 0);           /* notify */

    for (int i = 0; i < 2000000; i++) {
        u32 u = *(volatile unsigned short *)(unsigned long)(USED + 2);
        if (u != used_idx) { used_idx = u; return rd(RESP); }
    }
    return 0;
}

static void hdr(u32 type)
{
    for (int i = 0; i < 24; i += 4) wr(CMD + i, 0);
    wr(CMD + 0, type);
}

int _start(void)
{
    /* 设备初始化 */
    wr(VIO + 0x70, 1);
    wr(VIO + 0x70, 3);
    wr(VIO + 0x70, 0x0B);
    wr(VIO + 0x38, 8);
    wr64(VIO + 0x80, DESC);
    wr64(VIO + 0x90, AVAIL);
    wr64(VIO + 0xA0, USED);
    wr(VIO + 0x44, 1);
    wr(VIO + 0x70, 0x0F);

    /* 填一块 BGRA 图案 */
    for (int y = 0; y < 64; y++)
        for (int x = 0; x < 64; x++) {
            u32 px = 0xff000000u | ((u32)y * 4 << 16) | ((u32)x * 4 << 8) | 0x40u;
            wr(FB + ((u64)y * 64 + x) * 4, px);
        }

    hdr(0x0101);                 /* RESOURCE_CREATE_2D */
    wr(CMD + 24, 1);             /* id */
    wr(CMD + 28, 1);             /* B8G8R8A8_UNORM */
    wr(CMD + 32, 64);
    wr(CMD + 36, 64);
    if ((send_cmd(40) & 0xff00) != 0x1100) { uart('1'); return 1; }

    hdr(0x0106);                 /* RESOURCE_ATTACH_BACKING */
    wr(CMD + 24, 1);
    wr(CMD + 28, 1);
    wr64(CMD + 32, FB);
    wr(CMD + 40, 64 * 64 * 4);
    if ((send_cmd(48) & 0xff00) != 0x1100) { uart('2'); return 2; }

    hdr(0x0103);                 /* SET_SCANOUT */
    wr(CMD + 24, 0); wr(CMD + 28, 0);
    wr(CMD + 32, 64); wr(CMD + 36, 64);
    wr(CMD + 40, 0);             /* scanout_id */
    wr(CMD + 44, 1);             /* resource_id */
    if ((send_cmd(48) & 0xff00) != 0x1100) { uart('3'); return 3; }

    hdr(0x0104);                 /* RESOURCE_FLUSH */
    wr(CMD + 24, 0); wr(CMD + 28, 0);
    wr(CMD + 32, 64); wr(CMD + 36, 64);
    wr(CMD + 40, 1);
    if ((send_cmd(48) & 0xff00) != 0x1100) { uart('4'); return 4; }

    uart('G');
    for (;;) { __asm__ volatile("nop"); }
    return 0;
}
