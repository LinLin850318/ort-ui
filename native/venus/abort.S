// 验证异常投递：访问未映射地址 → 走 VBAR_EL1 + 0x200 的同步异常向量。
    .section .vec, "ax"
    .global vec_table
vec_table:
    .space 0x200
    mov w8, #65                // 'A'
    ldr x9, =0x09000000
    strb w8, [x9]
    mov x0, #0
    mov x8, #93
    svc #0

    .text
    .global _start
_start:
    ldr x0, =vec_table
    msr vbar_el1, x0
    isb
    ldr x6, =0x100000
    mov x4, #0x401
    str x4, [x6]               // 只映射 0..2MB
    ldr x5, =0x200003520
    msr tcr_el1, x5
    msr ttbr0_el1, x6
    ldr x7, =0x1005
    msr sctlr_el1, x7
    isb
    ldr x1, =0x70000000        // 未映射
    ldr x2, [x1]               // data abort
    mov x0, #1
    mov x8, #93
    svc #0
