/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * elfpat —— 把 ELF 的 PT_INTERP 改成相对路径
 *
 * 为什么需要：内核 exec 一个动态链接程序时，会直接按 PT_INTERP 里的路径
 * 去加载解释器（/system/bin/linker64）。这个动作在内核里完成，ptrace 拦不到
 * （nexec 能改写 openat 的参数，但改不了内核自己打开的 interp）。
 * 于是真机上「解包了 system.img 却一启动就 ENOENT」就是这么来的。
 *
 * 做法：把 interp 字符串的前导 '/' 去掉，变成 "system/bin/linker64"，
 * 再把客机进程的 cwd 设到 box root —— 内核按相对路径解析时正好落进盒子里。
 *
 * 用法：
 *   elfpat <输入 ELF> <输出 ELF>
 *   elfpat --check <ELF>          只打印 interp，不改
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <stdint.h>
#include <sys/stat.h>
#include <elf.h>

static unsigned char *read_all(const char *path, size_t *len)
{
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (n <= 0) { fclose(f); return NULL; }
    unsigned char *buf = malloc((size_t)n);
    if (!buf) { fclose(f); return NULL; }
    if (fread(buf, 1, (size_t)n, f) != (size_t)n) { free(buf); fclose(f); return NULL; }
    fclose(f);
    *len = (size_t)n;
    return buf;
}

/* 返回 interp 在文件中的偏移与长度；没有则 -1 */
static long find_interp(unsigned char *buf, size_t len, size_t *strlen_out)
{
    if (len < sizeof(Elf64_Ehdr)) return -1;
    Elf64_Ehdr *eh = (Elf64_Ehdr *)buf;
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0) return -1;
    if (eh->e_ident[EI_CLASS] != ELFCLASS64) return -1;
    if (eh->e_phentsize != sizeof(Elf64_Phdr)) return -1;
    if (eh->e_phoff + (size_t)eh->e_phnum * sizeof(Elf64_Phdr) > len) return -1;
    for (int i = 0; i < eh->e_phnum; i++) {
        Elf64_Phdr *ph = (Elf64_Phdr *)(buf + eh->e_phoff + (size_t)i * sizeof(Elf64_Phdr));
        if (ph->p_type != PT_INTERP) continue;
        if ((size_t)ph->p_offset + ph->p_filesz > len) return -1;
        char *s = (char *)(buf + ph->p_offset);
        *strlen_out = strnlen(s, ph->p_filesz);
        return (long)ph->p_offset;
    }
    return -1;
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: elfpat <输入> <输出> | elfpat --check <ELF>\n");
        return 2;
    }
    if (!strcmp(argv[1], "--check")) {
        if (argc < 3) return 2;
        size_t len = 0, sl = 0;
        unsigned char *buf = read_all(argv[2], &len);
        if (!buf) { fprintf(stderr, "读不了 %s: %s\n", argv[2], strerror(errno)); return 1; }
        long off = find_interp(buf, len, &sl);
        if (off < 0) printf("(静态或非 ELF64，无 PT_INTERP)\n");
        else printf("%s\n", (char *)(buf + off));
        free(buf);
        return 0;
    }
    if (argc < 3) return 2;
    size_t len = 0, sl = 0;
    unsigned char *buf = read_all(argv[1], &len);
    if (!buf) { fprintf(stderr, "读不了 %s: %s\n", argv[1], strerror(errno)); return 1; }
    long off = find_interp(buf, len, &sl);
    if (off < 0) {
        fprintf(stderr, "elfpat: %s 没有 PT_INTERP（静态程序或不是 ELF64）\n", argv[1]);
        free(buf);
        return 3;
    }
    char *s = (char *)(buf + off);
    if (s[0] == '/') {
        /* 去掉前导 '/',剩余字节清零 */
        memmove(s, s + 1, sl);
        s[sl - 1] = 0;
    }
    FILE *o = fopen(argv[2], "wb");
    if (!o) { fprintf(stderr, "写不了 %s: %s\n", argv[2], strerror(errno)); free(buf); return 1; }
    fwrite(buf, 1, len, o);
    fclose(o);
    chmod(argv[2], 0755);
    printf("interp 改为相对路径: %s\n", (char *)(buf + off));
    free(buf);
    return 0;
}
