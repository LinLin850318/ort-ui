// 最小内核：建页表 → 开 MMU → 走 UART 输出 → 验证 VA 到 PA 的重映射。
    .text
    .global _start
_start:
    ldr x0, =0x100000          // L1 表（512 项 × 2MB = 1GB 恒等映射）
    mov x1, #0
    mov x4, #0x401             // AF | valid | block
    mov w2, #512
1:  orr x3, x1, x4
    str x3, [x0], #8
    add x1, x1, #0x200000
    subs w2, w2, #1
    b.ne 1b

    // 把 VA 0x80000000（L1 索引 2）映射到 PA 0x200000，用来验证翻译确实生效
    ldr x0, =0x100000
    mov x3, #0x200000
    orr x3, x3, x4
    str x3, [x0, #16]

    ldr x5, =0x200003520       // TCR：T0SZ=32, 4KB, WB, inner-share, IPS=2
    ldr x6, =0x100000          // TTBR0
    ldr x7, =0x1005            // SCTLR：M | C | I
    msr tcr_el1, x5
    isb
    msr mair_el1, xzr
    msr ttbr0_el1, x6
    msr sctlr_el1, x7
    isb

    mov w8, #77                // 'M'
    ldr x9, =0x09000000        // PL011 DR
    strb w8, [x9]

    mov w10, #0x5a
    ldr x11, =0x80000000       // 走翻译 → PA 0x200000
    strb w10, [x11]
    ldr x12, =0x200000         // 恒等映射读同一块物理内存
    ldrb w13, [x12]
    cmp w13, #0x5a
    b.ne 2f
    mov w8, #89                // 'Y'
    b 3f
2:  mov w8, #78                // 'N'
3:  strb w8, [x9]

    mov x0, #0
    mov x8, #93
    svc #0
