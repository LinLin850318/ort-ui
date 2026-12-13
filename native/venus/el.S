// EL0/EL1 切换 + SVC 例外 + GIC 定时器 IRQ：期望输出 "TS"
    .text
    .global _start
_start:
    ldr x0, =vectors
    msr vbar_el1, x0

    ldr x1, =0x08000000
    mov w2, #1
    str w2, [x1]
    ldr x1, =0x08010000
    str w2, [x1]
    mov w2, #0xff
    str w2, [x1, #4]

    mov w2, #0x4000
    lsl w2, w2, #16
    ldr x1, =0x08000000
    str w2, [x1, #0x100]        // ISENABLER0：打开 PPI 30

    mov x0, #3000
    msr cntp_tval_el0, x0
    mov x0, #1
    msr cntp_ctl_el0, x0

    ldr x0, =0x3F0000
    msr sp_el0, x0
    ldr x0, =task
    msr elr_el1, x0
    msr spsr_el1, xzr
    eret

task:
    mov x19, #0x80000
1:  subs x19, x19, #1
    b.ne 1b
    mov x0, #3
    svc #0
    b .

    .balign 0x800
vectors:
    b .
    .balign 0x080
    b .
    .balign 0x080
    b .
    .balign 0x080
    b .
    .balign 0x200
    b .                         // 0x200 同 EL 同步
    .balign 0x080
    b .
    .balign 0x080
    b .
    .balign 0x100
    b sync                      // 0x400 低 EL 同步
    .balign 0x080
    b irq                       // 0x480 低 EL IRQ

sync:
    mov w8, #83
    ldr x9, =0x09000000
    strb w8, [x9]
    mov x0, #0
    mov x8, #93
    svc #0
    b .

irq:
    ldr x1, =0x08010000
    ldr w2, [x1, #0x0C]
    str w2, [x1, #0x10]
    mov w8, #84
    ldr x9, =0x09000000
    strb w8, [x9]
    eret
