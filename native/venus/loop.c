/* SPDX-License-Identifier: GPL-3.0-or-later */
int _start(void)
{
    int s = 0;
    for (int i = 1; i <= 10; i++) s += i;
    return s;
}
