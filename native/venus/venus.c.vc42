
/*
 * Venus —— 用户态整机虚拟引擎的 CPU 内核：aarch64 指令级解释器 + 自管客机物理内存
 * + 一组 HLE 系统调用。
 *
 * 为什么要它：root 才有 /dev/kvm，才谈得上 virtio + UEFI/GSI 那条整机路线。
 * 没有 root 的设备只能像 AndVM / VMOS 那样，在应用进程里软件模拟一台机器。
 * 这个文件就是那台机器的 CPU 与内存，不依赖 QEMU、不依赖 root、不加载内核模块。
 *
 * 边界写清楚，免得被当成魔法：
 *  - 解释执行，不做 JIT；实现 AArch64 整数子集，够跑静态链接 ELF 和自带引导器。
 *    浮点/SIMD、异常级别、页表与 MMU 还没做——跑 Android 需要它们，属于路线图。
 *  - 内存是一块 64 MB 客机物理内存，越界即 fault，不做宿主内存裸奔。
 *  - svc #0 走 HLE：write / exit / brk / clock_gettime / read 由宿主代跑。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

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
    uint64_t sp;
    uint64_t pc;
    uint32_t nzcv;

    /* 系统寄存器（EL1 视角）。跑内核必须有这一层，否则连 SCTLR.M 都读不到。 */
    uint64_t sctlr, ttbr0, ttbr1, tcr, mair, vbar;
    uint64_t elr, spsr, esr, far, sp_el0;
    uint32_t el;         /* 0=EL0, 1=EL1 */
    uint32_t daif;
} cpu_t;

static uint8_t *g_ram;
static uint64_t g_base, g_size;
static int g_trace;

static void die(const char *m) { fprintf(stderr, "venus: %s\n", m); exit(2); }

static uint8_t *g2h(uint64_t a, uint64_t len);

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
    int use_ttbr1;
    if (t0sz >= 63) return 0;
    use_ttbr1 = va >= (1ull << (64 - t0sz));
    int tsz = use_ttbr1 ? (int)((g_cpu->tcr >> 16) & 0x3f) : t0sz;
    if (tsz >= 63) return 0;

    uint64_t tbl = (use_ttbr1 ? g_cpu->ttbr1 : g_cpu->ttbr0) & ~0xfffull;
    int levels = (64 - tsz - 12) / 9;
    int start = 3 - levels;
    if (start < 0) start = 0;

    for (int lvl = start; lvl <= 3; lvl++) {
        int shift = 12 + 9 * (3 - lvl);
        uint64_t idx = (va >> shift) & 0x1ff;
        uint64_t d = phys_ld(tbl + idx * 8);
        if (!(d & 1)) return 0;
        if (lvl == 3) {
            if ((d & 3) != 3) return 0;      /* 末级必须是 page 描述符 */
            // 描述符 0..11 位是 valid/AF/属性，物理地址从第 12 位开始。
            return (d & 0x0000fffffffff000ull) | (va & 0xfffull);
        }
        if ((d & 3) == 1) {                   /* block 描述符 */
            // 2MB/1GB block：PA 在描述符的 [47:shift]，低位来自 VA。
            uint64_t mask = (1ull << shift) - 1;
            return (d & 0x0000fffffffff000ull) | (va & mask);
        }
        tbl = d & 0x0000fffffffff000ull;
    }
    return 0;
}

#define UART_PHYS 0x09000000ull
#define UART_SPAN 0x1000ull

static int mmio_write(uint64_t pa, uint64_t v, unsigned sz)
{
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
    return v;
}
static void st(uint64_t va, uint64_t v, unsigned sz)
{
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

static uint64_t rreg(cpu_t *c, int n) { return n == 31 ? c->sp : c->x[n]; }
static void wreg(cpu_t *c, int n, uint64_t v)
{
    if (n == 31) c->sp = v; else c->x[n] = v;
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
    case 0xDE00: *out = 62500000ull; return 1;              /* CNTFRQ_EL0 = 62.5 MHz */
    case 0xDE01: {                                          /* CNTPCT_EL0 */
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        *out = (uint64_t)ts.tv_sec * 62500000ull + (uint64_t)ts.tv_nsec * 625 / 10000;
        return 1;
    }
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
    default: return 0;   /* 只读或未实现的写，静默忽略：内核写 PMCR 之类的很常见 */
    }
}

static void trace(const cpu_t *c, uint32_t insn)
{
    if (!g_trace) return;
    fprintf(stderr, "pc=%08llx insn=%08x x0=%llx sp=%llx nzcv=%x\n",
            (unsigned long long)c->pc, insn, (unsigned long long)c->x[0],
            (unsigned long long)c->sp, c->nzcv);
}

/* 执行一条指令；返回 -1 表示继续，>=0 表示客机退出码。 */
static int step(cpu_t *c)
{
    uint32_t insn = (uint32_t)ld(c->pc, 4);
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

    /* SVC #0 */
    if ((insn & 0xffe0001f) == 0xd4000001) {
        int rc = do_svc(c);
        if (rc >= 0) return rc;
        c->pc = next;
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

    /* MOVZ / MOVN / MOVK */
    if ((insn & 0x7f800000) == 0x52800000) {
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

    /* CSEL / CSINC 家族里只做 CSEL */
    if ((insn & 0x1fe00c00) == 0x1a800000) {
        uint32_t cond = (insn >> 12) & 0xf;
        uint64_t v = cond_ok(cond, c->nzcv) ? c->x[rn] : c->x[rm];
        c->x[rd] = is64 ? v : (uint32_t)v;
        c->pc = next;
        return -1;
    }

    /* LDR / STR 单寄存器的 pre/post-index（imm9） */
    if ((insn & 0x3b200000) == 0x38000000 && ((insn >> 10) & 3) != 0) {
        unsigned size = 1u << ((insn >> 30) & 3);
        int load = (insn >> 22) & 1;
        uint32_t mode9 = (insn >> 10) & 3;      /* 1=post, 3=pre, 2=unprivileged(按offset处理) */
        int64_t off = sx((insn >> 12) & 0x1ff, 9);
        uint64_t base = rreg(c, (int)rn);
        uint64_t addr = (mode9 == 1) ? base : base + (uint64_t)off;
        if (load) {
            uint64_t v = ld(addr, size);
            c->x[rd] = is64 ? v : (uint32_t)v;
        } else {
            st(addr, c->x[rd], size);
        }
        if (mode9 == 1) wreg(c, (int)rn, base + (uint64_t)off);
        else if (mode9 == 3) wreg(c, (int)rn, base + (uint64_t)off);
        c->pc = next;
        return -1;
    }

    /* LDR / STR 无偏移（unsigned offset） */
    if ((insn & 0x3b000000) == 0x39000000) {
        unsigned size = 1u << ((insn >> 30) & 3);
        int load = (insn >> 22) & 1;
        uint64_t addr = c->x[rn] + (uint64_t)((insn >> 10) & 0xfff) * size;
        if (load) {
            uint64_t v = ld(addr, size);
            c->x[rd] = is64 ? v : (uint32_t)v;
        } else {
            st(addr, c->x[rd], size);
        }
        c->pc = next;
        return -1;
    }

    /* LDP / STP：offset / post-index / pre-index 三种寻址 */
    if ((insn & 0x3a000000) == 0x28000000) {
        unsigned size = 4u << ((insn >> 31) & 1);
        int load = (insn >> 22) & 1;
        uint32_t mode = (insn >> 23) & 3;   /* 0/2=offset, 1=post-index, 3=pre-index */
        int64_t off = sx((insn >> 15) & 0x7f, 7) * (int64_t)size;
        uint64_t base = rreg(c, (int)rn);
        // 只有 post-index 用原基址；offset / pre-index 都要加偏移。
        uint64_t addr = (mode == 1) ? base : base + (uint64_t)off;
        uint32_t rt2 = (insn >> 10) & 31;
        if (load) {
            uint64_t v1 = ld(addr, size), v2 = ld(addr + size, size);
            c->x[rd] = v1;
            c->x[rt2] = v2;
        } else {
            st(addr, c->x[rd], size);
            st(addr + size, c->x[rt2], size);
        }
        // post-index 的回写量是 imm7*size（这里就是 #0x20），不是固定的 2*size。
        if (mode == 1) wreg(c, (int)rn, base + (uint64_t)off);
        else if (mode == 3) wreg(c, (int)rn, base + (uint64_t)off);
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

    fprintf(stderr, "venus: 未实现指令 %08x @ pc=%llx\n", insn, (unsigned long long)c->pc);
    return 126;
}

/* ---- ELF64 装载 ---- */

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

/* ---- 入口 ---- */

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: venus <guest.elf> [--trace]\n");
        return 2;
    }
    g_trace = getenv("VENUS_TRACE") != NULL;

    FILE *f = fopen(argv[1], "rb");
    if (!f) { perror("open"); return 2; }
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n <= 0) { fprintf(stderr, "venus: 空文件（可能只下载了一半）\n"); return 2; }
    uint8_t *buf = malloc((size_t)n);
    if (fread(buf, 1, (size_t)n, f) != (size_t)n) { fprintf(stderr, "venus: 读文件不完整\n"); return 2; }
    fclose(f);

    g_size = GUEST_RAM;
    g_ram = calloc(1, g_size);
    if (!g_ram) die("分配客机内存失败");
    g_base = GUEST_BASE;

    cpu_t cpu;
    memset(&cpu, 0, sizeof(cpu));
    cpu.pc = load_elf(buf, (size_t)n);
    cpu.sp = GUEST_BASE + g_size - 0x1000;
    cpu.x[28] = 0;  /* 客机不依赖 TLS 时的占位 */
    free(buf);

    g_cpu = &cpu;
    for (;;) {
        // _start 直接 return 时 x30=0，跳到 0 视为"客机主函数返回"，用 x0 当退出码。
        if (cpu.pc == 0) return (int)cpu.x[0];
        if (setjmp(g_fault)) {
            // 翻译/访存失败：按 AArch64 语义投递 synchronous exception 到 EL1。
            uint64_t vec = cpu.vbar & ~0x7ffull;
            uint64_t spsr = ((uint64_t)cpu.nzcv << 28) | 0x5;   /* EL1h */
            cpu.elr = cpu.pc;
            cpu.spsr = spsr;
            cpu.el = 1;
            if (vec == 0) {
                fprintf(stderr, "venus: 客机访存故障 @ far=%llx esr=%llx（未设置 VBAR_EL1）\n",
                        (unsigned long long)cpu.far, (unsigned long long)cpu.esr);
                return 128;
            }
            cpu.pc = vec + 0x200;   /* 同 EL、同步 */
            continue;
        }
        cpu.x[31] = 0;   // xzr 恒零，防止误写留下脏值
        int rc = step(&cpu);
        if (rc >= 0) return rc;
    }
}
