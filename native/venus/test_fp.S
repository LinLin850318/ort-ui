/* 浮点标量指令自测：在 Venus 上跑一遍编译器最常生成的 FP 指令，把结果打到 UART。
 *
 * 期望输出 "5225OK"：
 *   (1.5*2.0)+2.0 = 5.0        → FMUL / FADD / FCVTZS
 *   sqrt(5.0)     = 2.23…      → FSQRT / FCVTZS
 *   5.0/2.0       = 2.5        → FDIV / FCVTZS
 *   1.25*4.0      = 5.0        → 双精度 FMOV / FMUL / FCVTZS
 *   FCMP 5.0>2.5 与 2.5<5.0    → NZCV
 */
    .text
    .globl _start

/* 0x09000000 = PL011 UART，引擎按 MMIO 接住 */
putc:
    movz x3, #0x0900, lsl #16
    strb w0, [x3]
    ret

_start:
    /* s0 = 1.5f, s1 = 2.0f（用整数字面量装位模式，避开 FMOV 立即数形式） */
    mov  w0, #0x3FC00000
    fmov s0, w0
    mov  w1, #0x40000000
    fmov s1, w1

    fmul s2, s0, s1                 /* 3.0 */
    fadd s2, s2, s1                 /* 5.0 */
    fcvtzs w2, s2
    add  w2, w2, #48
    mov  w0, w2
    bl   putc                       /* '5' */

    fsqrt s3, s2                    /* 2.236… */
    fcvtzs w2, s3
    add  w2, w2, #48
    mov  w0, w2
    bl   putc                       /* '2' */

    fdiv s4, s2, s1                 /* 2.5 */
    fcvtzs w2, s4
    add  w2, w2, #48
    mov  w0, w2
    bl   putc                       /* '2' */

    /* 双精度：1.25 * 4.0 = 5.0（用 d5-d7，不能碰 s2/s4，否则单精度断言会被覆盖） */
    movz x0, #0x3FF4, lsl #48
    fmov d5, x0
    movz x0, #0x4010, lsl #48
    fmov d6, x0
    fmul d7, d5, d6
    fcvtzs x2, d7
    add  w2, w2, #48
    mov  w0, w2
    bl   putc                       /* '5' */

    /* FCMP：5.0 > 2.5 应成立 */
    fcmp s2, s4
    b.gt 1f
    mov  w0, #'N'
    bl   putc
    b    2f
1:  mov  w0, #'O'
    bl   putc
2:
    /* 反向：2.5 < 5.0 应成立 */
    fcmp s4, s2
    b.lt 3f
    mov  w0, #'N'
    bl   putc
    b    4f
3:  mov  w0, #'K'
    bl   putc
4:
    mov  w0, #'\n'
    bl   putc

    /* 退出 */
    mov x0, #0
    mov x8, #93
    svc #0
5:  b 5b