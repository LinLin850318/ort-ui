/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * xphook —— 客机侧的 native 内联 Hook 引擎
 *
 * LSPosed 的本质是「把目标函数入口改道到自己的实现，同时保留原函数可调用」。
 * 这里实现这一层（不含 ART/Java 层）：
 *   - x86_64：入口写 12 字节绝对跳转（mov rax, imm64; jmp rax）
 *   - aarch64：入口写 16 字节（ldr x16, #8; br x16; .quad addr）
 *   - 原入口被搬进 trampoline，末尾再跳回 target+len
 *   - 安装前扫描这 N 字节里有没有控制流指令（call/jmp/ret/b），有就拒绝，
 *     避免把一条指令劈成两半——这比"什么都不查直接改"安全得多
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <sys/mman.h>
#include <errno.h>

#define XP_MAX 32

typedef struct {
    int used;
    void *target;
    void *detour;
    void *tramp;
    int len;
    unsigned char saved[32];
} xp_hook_t;

static xp_hook_t g_hooks[XP_MAX];

#if defined(__x86_64__)
#  define PATCH_LEN 12
/*
 * 最小 x86_64 指令长度解码：只需要把「整条指令」搬进 trampoline，
 * 少一个字节就会把一条指令劈成两半，trampoline 一执行就崩（踩过）。
 * 覆盖常见函数序言：endbr64 / push / mov / lea / sub rsp / xor / mov r/m。
 * 返回指令长度，遇到控制流返回 -1。
 */
static int insn_info(const unsigned char *p, int avail, int *rip_off)
{
    if (rip_off) *rip_off = -1;
    int i = 0;
    /* 前缀 */
    while (i < avail) {
        unsigned char b = p[i];
        if (b == 0x66 || b == 0x67 || b == 0xF2 || b == 0xF3 || b == 0xF0) { i++; continue; }
        if (b >= 0x40 && b <= 0x4F) { i++; continue; }   /* REX */
        break;
    }
    if (i >= avail) return -1;
    unsigned char op = p[i++];

    if (op == 0x0F) {
        if (i >= avail) return -1;
        unsigned char op2 = p[i++];
        if (op2 == 0x1E) {                     /* endbr64 / endbr32 */
            if (i < avail && (p[i] == 0xFA || p[i] == 0xFB)) return i + 1;
        }
        if (op2 == 0x05) return i;             /* syscall */
        if (op2 == 0x1F) {                     /* nop r/m */
            if (i >= avail) return -1;
            unsigned char modrm = p[i];
            int len = i + 1;
            int mod = modrm >> 6, rm = modrm & 7;
            if (mod != 3 && rm == 4) len++;
            if (mod == 0 && rm == 5) len += 4;
            else if (mod == 1) len += 1;
            else if (mod == 2) len += 4;
            return len;
        }
        return -1;                             /* 其它 0F 指令不猜 */
    }

    if (op >= 0x50 && op <= 0x5F) return i;    /* push/pop */
    if (op == 0x90) return i;
    if (op == 0xC3 || op == 0xC2 || op == 0xE8 || op == 0xE9 || op == 0xEB || op == 0xCC) return -1;

    if (op >= 0xB8 && op <= 0xBF) {            /* mov reg, imm32/64 */
        return i + 4;
    }
    if (op == 0x83) {                          /* grp1 r/m, imm8 */
        if (i >= avail) return -1;
        unsigned char modrm = p[i];
        int len = i + 1 + 1;
        int mod = modrm >> 6, rm = modrm & 7;
        if (mod != 3 && rm == 4) len++;
        if (mod == 0 && rm == 5) len += 4;
        else if (mod == 1) len += 1;
        else if (mod == 2) len += 4;
        return len;
    }
    if (op == 0x81 || op == 0xC7) {            /* grp1 r/m, imm32 */
        if (i >= avail) return -1;
        unsigned char modrm = p[i];
        int len = i + 1 + 4;
        int mod = modrm >> 6, rm = modrm & 7;
        if (mod != 3 && rm == 4) len++;
        if (mod == 0 && rm == 5) { if (rip_off) *rip_off = len; len += 4; }
        else if (mod == 1) len += 1;
        else if (mod == 2) len += 4;
        return len;
    }

    /* 通用 modrm 指令 */
    switch (op) {
    case 0x88: case 0x89: case 0x8A: case 0x8B:
    case 0x01: case 0x03: case 0x29: case 0x2B:
    case 0x31: case 0x33: case 0x39: case 0x3B:
    case 0x85: case 0x8D: case 0x21: case 0x23: case 0x09: case 0x0B:
    case 0xD1: case 0xD3: case 0xC1: {
        if (i >= avail) return -1;
        unsigned char modrm = p[i];
        int len = i + 1;
        int mod = modrm >> 6, rm = modrm & 7;
        if (mod != 3 && rm == 4) len++;
        if (mod == 0 && rm == 5) { if (rip_off) *rip_off = len; len += 4; }
        else if (mod == 1) len += 1;
        else if (mod == 2) len += 4;
        if (op == 0xC1) len += 1;
        return len;
    }
    case 0xFF:
        /* FF /4 jmp, FF /5 call → 拒绝；其余按 modrm 长度算 */
        return -1;
    }
    return -1;
}

/* 累计到至少 n 字节，且每条指令都完整；返回总长度，失败返回 -1 */
static int patch_length(const unsigned char *p, int need)
{
    int off = 0;
    while (off < need) {
        int l = insn_info(p + off, 32 - off, NULL);
        if (l <= 0) return -1;
        off += l;
    }
    return off;
}

static int region_is_safe(const unsigned char *p, int n) { (void)p; (void)n; return 1; }
/* 5 字节 E9 rel32 跳转：同进程内两个地址几乎总在 ±2GB 内，
   这样短函数（只有 5~8 字节）也能 hook，不必等凑够 12 字节。 */
static int write_rel5(unsigned char *dst, const void *from, const void *to)
{
    intptr_t rel = (intptr_t)to - ((intptr_t)from + 5);
    if (rel > 0x7FFFFFFFLL || rel < -0x7FFFFFFFLL) return -1;
    dst[0] = 0xE9;
    int32_t r32 = (int32_t)rel;
    memcpy(dst + 1, &r32, 4);
    return 0;
}

/* 用 r11 而不是 rax：rax 是返回值寄存器，也算 varargs 的 al。
   trampoline 里先把结果算进 eax，再 `mov rax, 回去的地址` 就会把结果冲掉
   （踩过：原函数经 trampoline 调出来是个像指针的垃圾数）。r11 是纯 scratch。 */
static void write_jump(unsigned char *dst, const void *addr)
{
    dst[0] = 0x48; dst[1] = 0xB8;                 /* mov rax, imm64 */
    memcpy(dst + 2, &addr, 8);
    dst[10] = 0xFF; dst[11] = 0xE0;               /* jmp rax —— 12 字节，正好是 patch 长度 */
}

/* 跳回原函数时用 push/ret 而不是间接 jmp：
   带 IBT 的机器上，间接跳到非 endbr 开头的指令会被拦，push+ret 不受这个限制 */
static void write_jump_back(unsigned char *dst, const void *addr)
{
    dst[0] = 0x49; dst[1] = 0xBB;                 /* mov r11, imm64 */
    memcpy(dst + 2, &addr, 8);
    dst[10] = 0x41; dst[11] = 0x53;               /* push r11 */
    dst[12] = 0xC3;                               /* ret */
}
#elif defined(__aarch64__)
#  define PATCH_LEN 16
static int region_is_safe(const unsigned char *p, int n)
{
    for (int i = 0; i + 3 < n; i += 4) {
        uint32_t w;
        memcpy(&w, p + i, 4);
        uint32_t top = w >> 26;
        if (top == 0x05) return 0;   /* b  */
        if (top == 0x25) return 0;   /* bl */
        if ((w & 0xFFFFFC1F) == 0xD65F0000) return 0;  /* ret */
    }
    return 1;
}
static void write_jump(unsigned char *dst, const void *addr)
{
    const uint32_t ldr = 0x58000050;   /* ldr x16, #8 */
    const uint32_t br  = 0xD61F0200;   /* br x16 */
    memcpy(dst, &ldr, 4);
    memcpy(dst + 4, &br, 4);
    memcpy(dst + 8, &addr, 8);
}
static void write_jump_back(unsigned char *dst, const void *addr) { write_jump(dst, addr); }

/* AArch64 定长 4 字节：只要按 4 字节对齐、且这几条里没有 b/bl/ret 就安全 */
static int insn_info(const unsigned char *p, int avail, int *rip_off)
{
    (void)p; (void)avail;
    if (rip_off) *rip_off = -1;
    return 4;
}
static int patch_length(const unsigned char *p, int need)
{
    int len = (need + 3) & ~3;
    if (len > 32) return -1;
    if (!region_is_safe(p, len)) return -1;
    return len;
}
/* b imm26，范围 ±128MB，同一 .so 内足够 */
static int write_rel5(unsigned char *dst, const void *from, const void *to)
{
    intptr_t rel = ((intptr_t)to - (intptr_t)from) >> 2;
    if (rel > 0x1FFFFFFLL || rel < -0x1FFFFFFLL) return -1;
    uint32_t insn = 0x14000000u | ((uint32_t)rel & 0x03FFFFFFu);
    memcpy(dst, &insn, 4);
    return 0;
}
#else
#  error "xphook 只支持 x86_64 / aarch64"
#endif

static void *alloc_exec(size_t n)
{
    void *p = mmap(NULL, n, PROT_READ | PROT_WRITE | PROT_EXEC,
                   MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    return p == MAP_FAILED ? NULL : p;
}

/*
 * trampoline 必须落在 target ±2GB 内：被搬走的指令里可能有 RIP 相对寻址，
 * 重定位用的是 32 位位移，trampoline 跑到 0x7f… 那种地址就必然溢出。
 */
#ifndef MAP_FIXED_NOREPLACE
#  define MAP_FIXED_NOREPLACE 0x100000
#endif
static void *alloc_near(void *target, size_t n)
{
    uintptr_t base = (uintptr_t)target & ~(uintptr_t)0xFFF;
    for (uintptr_t d = 0x1000; d < 0x40000000ULL; d += 0x1000) {
        void *p = mmap((void *)(base + d), n, PROT_READ | PROT_WRITE | PROT_EXEC,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
        if (p != MAP_FAILED) return p;
        if (base > d) {
            void *q = mmap((void *)(base - d), n, PROT_READ | PROT_WRITE | PROT_EXEC,
                           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
            if (q != MAP_FAILED) return q;
        }
    }
    return NULL;
}

void *xp_hook(void *target, void *detour)
{
    if (!target || !detour) return NULL;
    int slot = -1;
    for (int i = 0; i < XP_MAX; i++) if (!g_hooks[i].used) { slot = i; break; }
    if (slot < 0) return NULL;

    long pg = sysconf(_SC_PAGESIZE);
    uintptr_t page = (uintptr_t)target & ~(uintptr_t)(pg - 1);
    if (mprotect((void *)page, (size_t)pg * 2, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        fprintf(stderr, "[xp] mprotect 失败: %s\n", strerror(errno));
        return NULL;
    }

    unsigned char *t = (unsigned char *)target;
    int wide = 0;
    int plen = patch_length(t, 5);
    if (plen < 0) { plen = patch_length(t, PATCH_LEN); wide = 1; }
    if (plen < 0 || plen > 32) {
        fprintf(stderr, "[xp] 目标入口解不出完整指令（或有控制流），拒绝内联 patch\n");
        return NULL;
    }

    unsigned char *tramp = (unsigned char *)alloc_near((void *)t, 64);
    if (!tramp) tramp = (unsigned char *)alloc_exec(64);
    if (!tramp) return NULL;
    /* 逐条搬指令，并把 RIP 相对寻址重定位到 trampoline 里的新地址。
       不重定位的话，`mov g_salt(%rip), %edx` 搬过去仍按原位移算地址，
       读出来是随机内存——表现就是"原函数经 trampoline 调不到原结果"。 */
    int off = 0;
    while (off < plen) {
        int rip = -1;
        int l = insn_info(t + off, 32 - off, &rip);
        if (l <= 0) { munmap(tramp, 64); return NULL; }
        memcpy(tramp + off, t + off, (size_t)l);
        if (getenv("XP_DEBUG")) fprintf(stderr, "[xp] insn off=%d len=%d rip=%d\n", off, l, rip);
        if (rip >= 0) {
            int32_t disp;
            memcpy(&disp, t + off + rip, 4);
            intptr_t abs = (intptr_t)(t + off + rip + 4) + disp;
            intptr_t nd = abs - (intptr_t)(tramp + off + rip + 4);
            if (nd > 0x7FFFFFFFLL || nd < -0x7FFFFFFFLL) {
                fprintf(stderr, "[xp] trampoline 离目标太远，RIP 相对位移溢出，放弃这次 hook\n");
                munmap(tramp, 64);
                return NULL;
            }
            int32_t nd32 = (int32_t)nd;
            memcpy(tramp + off + rip, &nd32, 4);
            if (getenv("XP_DEBUG")) fprintf(stderr, "[xp]   reloc abs=%p nd=%ld\n", (void *)abs, (long)nd);
        }
        off += l;
    }
    if (write_rel5(tramp + plen, tramp + plen, t + plen) != 0)
        write_jump_back(tramp + plen, t + plen);
    if (getenv("XP_DEBUG")) {
        fprintf(stderr, "[xp] t=%p tramp=%p plen=%d\n  t   :", (void *)t, (void *)tramp, plen);
        for (int i = 0; i < plen + 12; i++) fprintf(stderr, " %02x", t[i]);
        fprintf(stderr, "\n  trmp:");
        for (int i = 0; i < plen + 12; i++) fprintf(stderr, " %02x", tramp[i]);
        fprintf(stderr, "\n");
    }

    xp_hook_t *h = &g_hooks[slot];
    h->used = 1;
    h->target = target;
    h->detour = detour;
    h->tramp = tramp;
    h->len = plen;
    memcpy(h->saved, t, (size_t)plen);

    if (!wide) {
        if (write_rel5(t, t, detour) != 0) { wide = 1; write_jump(t, detour); }
    } else {
        write_jump(t, detour);
    }
    __builtin___clear_cache((char *)t, (char *)t + plen);
    return tramp;
}

int xp_unhook(void *target)
{
    for (int i = 0; i < XP_MAX; i++) {
        xp_hook_t *h = &g_hooks[i];
        if (!h->used || h->target != target) continue;
        long pg = sysconf(_SC_PAGESIZE);
        uintptr_t page = (uintptr_t)target & ~(uintptr_t)(pg - 1);
        mprotect((void *)page, (size_t)pg * 2, PROT_READ | PROT_WRITE | PROT_EXEC);
        memcpy(h->target, h->saved, (size_t)h->len);
        __builtin___clear_cache((char *)h->target, (char *)h->target + h->len);
        munmap(h->tramp, 64);
        memset(h, 0, sizeof(*h));
        return 0;
    }
    return -1;
}

int xp_active(void *target)
{
    for (int i = 0; i < XP_MAX; i++)
        if (g_hooks[i].used && g_hooks[i].target == target) return 1;
    return 0;
}

int xp_count(void)
{
    int n = 0;
    for (int i = 0; i < XP_MAX; i++) if (g_hooks[i].used) n++;
    return n;
}