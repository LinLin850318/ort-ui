// 客机侧 virtio-mmio console：建队列 → notify → 校验 used 环前进。期望输出 "KV"
    .text
    .global _start
_start:
    ldr x0, =0x0A000000

    mov w1, #1
    str w1, [x0, #0x070]        // ACKNOWLEDGE
    mov w1, #3
    str w1, [x0, #0x070]        // DRIVER

    mov w1, #8
    str w1, [x0, #0x038]        // QueueNum
    ldr x2, =0x3000000
    str w2, [x0, #0x080]
    lsr x3, x2, #32
    str w3, [x0, #0x084]
    ldr x2, =0x3010000
    str w2, [x0, #0x090]
    lsr x3, x2, #32
    str w3, [x0, #0x094]
    ldr x2, =0x3020000
    str w2, [x0, #0x0A0]
    lsr x3, x2, #32
    str w3, [x0, #0x0A4]
    mov w1, #1
    str w1, [x0, #0x044]        // QueueReady

    mov w1, #0x0B
    str w1, [x0, #0x070]        // DRIVER_OK

    // 描述符 0：指向 "K"
    ldr x2, =0x3030000
    ldr x3, =0x3000000
    str x2, [x3]                // addr
    mov w4, #1
    str w4, [x3, #8]            // len = 1
    str wzr, [x3, #12]          // flags = 0
    str wzr, [x3, #14]

    // avail：idx = 1, ring[0] = 0
    ldr x3, =0x3010000
    strh wzr, [x3]
    mov w4, #1
    strh w4, [x3, #2]
    strh wzr, [x3, #4]

    ldr x5, =0x3030000
    mov w6, #75
    strb w6, [x5]

    mov w1, #0
    str w1, [x0, #0x050]        // notify

    ldr x3, =0x3020000
    ldrh w7, [x3, #2]
    cmp w7, #1
    b.ne 1f
    mov w8, #86                 // 'V'
    b 2f
1:  mov w8, #78                 // 'N'
2:  ldr x9, =0x09000000
    strb w8, [x9]

    mov x0, #0
    mov x8, #93
    svc #0
