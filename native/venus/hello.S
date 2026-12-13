// 最小的 aarch64 客机程序：write(1, "venus\n", 6) 然后 exit(0)。
    .text
    .global _start
_start:
    mov x0, #1
    adrp x1, msg
    add  x1, x1, :lo12:msg
    mov x2, #6
    mov x8, #64
    svc #0
    mov x0, #7
    mov x8, #93
    svc #0
    .data
msg:
    .ascii "venus\n"
