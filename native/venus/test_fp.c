/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 浮点 C 用例：验证引擎能跑编译器生成的 FP 指令序列（含 FP 访存、融合乘加）。
 * 期望输出 "55512"：5.0 / 5.0 / 1.5^4 截断 / 5.0*2.4 截断。 */
static volatile float fa = 1.5f, fb = 2.0f;
static volatile double da = 1.25, db = 4.0;
static void pc(char c) { *(volatile unsigned char *)0x09000000UL = (unsigned char)c; }
static void num(int n) { if (n >= 10) num(n / 10); pc((char)('0' + n % 10)); }
void _start(void)
{
    float s = fa * fb + fb;         /* 5.0 */
    num((int)s);
    double d = da * db;             /* 5.0 */
    num((int)d);
    float f = 1.0f;
    for (int i = 0; i < 4; i++) f = f * 1.5f;   /* 5.0625 → 5 */
    num((int)f);
    num((int)(s * 2.4f));           /* 12 */
    pc('\n');
    register long x0 __asm__("x0") = 0;
    register long x8 __asm__("x8") = 93;
    __asm__ volatile("svc #0" : : "r"(x0), "r"(x8) : "memory");
    for (;;) { }
}
