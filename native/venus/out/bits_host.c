/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <stdio.h>
int main(void){
    unsigned x = 0xBEEF1234;
    int s = 0;
    s += (int)((x >> 7) & 0x1ff);
    s += (int)(x % 97);
    s += __builtin_clz(x);
    s += (int)((x << 3) >> 29);
    int v = -1234;
    s += v / 7;
    s += (int)(x >> 28);
    printf("%d\n", s & 0x7f);
    return s & 0x7f;
}
