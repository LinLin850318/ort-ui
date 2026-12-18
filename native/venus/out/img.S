    .text
    b start
    .space 0x34
    .word 0x644d5241        // "ARM\x64" @0x38
    .word 0
start:
    ldr w1, [x0]
    ldr w2, =0xedfe0dd0
    cmp w1, w2
    b.ne 1f
    mov w8, #68             // 'D'
    b 2f
1:  mov w8, #88             // 'X'
2:  ldr x9, =0x09000000
    strb w8, [x9]
    mov w8, #66             // 'B'
    strb w8, [x9]
    mov x0, #0
    mov x8, #93
    svc #0
