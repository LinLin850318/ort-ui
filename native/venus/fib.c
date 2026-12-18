/* SPDX-License-Identifier: GPL-3.0-or-later */
static int fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }

static int slen(const char *s)
{
    int n = 0;
    while (s[n]) n++;
    return n;
}

int _start(void)
{
    const char *m = "venus engine";
    return fib(12) + slen(m);   /* 144 + 12 = 156 -> 退出码 156 */
}
