/* SPDX-License-Identifier: GPL-3.0-or-later */
/* memexec —— 不经过 execve 也能把 ELF 跑起来。
 *
 * 为什么需要它：容器根目录在 /data/user/0/<包名>/files 下，很多 ROM 把这个
 * 分区挂成 noexec（app_data_file 只允许读、不允许执行），于是盒子根里的任何
 * 程序 execve 都返回 EACCES（界面上那行 error=13 Permission denied 就是它）。
 * jniLibs 里的副本能执行，但只能放我们预置的那十几个，放不进用户导入的系统。
 *
 * 这里改成"自己在内存里拼一个进程映像"：把 PT_LOAD 段 mmap 成匿名页、拷进去、
 * 按段权限 mprotect，处理 R_*_RELATIVE 重定位，铺好 argv/envp/auxv，再跳 entry。
 * 匿名可执行映射在 app 域是允许的，所以这条路绕开了文件系统的 noexec。
 *
 * 只支持静态 PIE / 静态可执行（我们自己的工具、以及系统里的静态二进制）。
 * 动态链接的程序要靠 linker64，那是另一件事，这里会明确拒绝而不是假装成功。
 */
#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <elf.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <signal.h>

#ifndef MAP_ANONYMOUS
#define MAP_ANONYMOUS MAP_ANON
#endif

#define STACK_SIZE (1024 * 1024)

static uint64_t page_down(uint64_t v)
{
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0) ps = 4096;
    return v & ~(uint64_t)(ps - 1);
}

static uint64_t page_up(uint64_t v)
{
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0) ps = 4096;
    return (v + (uint64_t)ps - 1) & ~(uint64_t)(ps - 1);
}

/* 把映像映射到它自己要求的地址上；ET_DYN 用 bias 平移 */
static int map_segments(const unsigned char *img, size_t len, const Elf64_Ehdr *eh,
                        uint64_t bias, uint64_t *out_min, uint64_t *out_max)
{
    uint64_t lo = UINT64_MAX, hi = 0;
    for (int i = 0; i < eh->e_phnum; i++) {
        const Elf64_Phdr *ph = (const Elf64_Phdr *)(img + eh->e_phoff + (size_t)i * eh->e_phentsize);
        if (ph->p_type != PT_LOAD || ph->p_memsz == 0) continue;
        uint64_t vaddr = page_down(ph->p_vaddr + bias);
        uint64_t off = vaddr - (ph->p_vaddr + bias - (ph->p_vaddr & (page_down(ph->p_vaddr + 1) - 1)));
        (void)off;
        uint64_t start = page_down(ph->p_vaddr + bias);
        uint64_t seg_end = page_up(ph->p_vaddr + bias + ph->p_memsz);
        if (start < lo) lo = start;
        if (seg_end > hi) hi = seg_end;

        void *want = (void *)start;
        void *got = mmap(want, seg_end - start, PROT_READ | PROT_WRITE,
                         MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
        if (got == MAP_FAILED) return -1;

        uint64_t foff = ph->p_offset;
        uint64_t fsz = ph->p_filesz;
        uint64_t dst = ph->p_vaddr + bias;
        if (foff + fsz > len) fsz = (len > foff) ? (len - foff) : 0;
        if (fsz) memcpy((void *)(uintptr_t)dst, img + foff, (size_t)fsz);
        if (ph->p_memsz > fsz)
            memset((void *)(uintptr_t)(dst + fsz), 0, (size_t)(ph->p_memsz - fsz));

    }
    if (lo == UINT64_MAX) return -1;
    *out_min = lo;
    *out_max = hi;
    return 0;
}

/* 重定位都做完之后再收紧权限：先收紧的话写 reloc 会直接段错误 */
static void protect_segments(const unsigned char *img, const Elf64_Ehdr *eh, uint64_t bias)
{
    for (int i = 0; i < eh->e_phnum; i++) {
        const Elf64_Phdr *ph = (const Elf64_Phdr *)(img + eh->e_phoff + (size_t)i * eh->e_phentsize);
        if (ph->p_type != PT_LOAD || ph->p_memsz == 0) continue;
        uint64_t start = page_down(ph->p_vaddr + bias);
        uint64_t seg_end = page_up(ph->p_vaddr + bias + ph->p_memsz);
        int prot = 0;
        if (ph->p_flags & PF_R) prot |= PROT_READ;
        if (ph->p_flags & PF_W) prot |= PROT_WRITE;
        if (ph->p_flags & PF_X) prot |= PROT_EXEC;
        if (prot == 0) prot = PROT_READ;
        mprotect((void *)(uintptr_t)start, (size_t)(seg_end - start), prot);
    }
}

/* AT_PHDR 要给"程序头表加载后的地址"，不是文件偏移 */
static uint64_t phdr_vaddr(const unsigned char *img, const Elf64_Ehdr *eh, uint64_t bias)
{
    for (int i = 0; i < eh->e_phnum; i++) {
        const Elf64_Phdr *ph = (const Elf64_Phdr *)(img + eh->e_phoff + (size_t)i * eh->e_phentsize);
        if (ph->p_type != PT_LOAD) continue;
        if (eh->e_phoff >= ph->p_offset && eh->e_phoff < ph->p_offset + ph->p_filesz)
            return ph->p_vaddr + (eh->e_phoff - ph->p_offset) + bias;
    }
    return bias + eh->e_phoff;
}

/* 只做 RELATIVE / IRELATIVE：静态 PIE 只用这两类 */
static int apply_relocs(const unsigned char *img, const Elf64_Ehdr *eh, uint64_t bias)
{
    for (int i = 0; i < eh->e_phnum; i++) {
        const Elf64_Phdr *ph = (const Elf64_Phdr *)(img + eh->e_phoff + (size_t)i * eh->e_phentsize);
        if (ph->p_type != PT_DYNAMIC) continue;
        const Elf64_Dyn *dyn = (const Elf64_Dyn *)(img + ph->p_offset);
        uint64_t rela = 0, relasz = 0, relaent = sizeof(Elf64_Rela);
        for (; dyn->d_tag != DT_NULL; dyn++) {
            /* d_ptr 是映像内的虚拟地址，ET_DYN 要加 bias 才是进程里的地址 */
            if (dyn->d_tag == DT_RELA) rela = dyn->d_un.d_ptr + bias;
            else if (dyn->d_tag == DT_RELASZ) relasz = dyn->d_un.d_val;
            else if (dyn->d_tag == DT_RELAENT) relaent = dyn->d_un.d_val;
        }
        if (!rela || !relasz) return 0;
        uint64_t cnt = relasz / (relaent ? relaent : sizeof(Elf64_Rela));
        for (uint64_t k = 0; k < cnt; k++) {
            const Elf64_Rela *r = (const Elf64_Rela *)(uintptr_t)(rela + k * relaent);
            uint64_t *slot = (uint64_t *)(uintptr_t)(bias + r->r_offset);
            unsigned type = (unsigned)ELF64_R_TYPE(r->r_info);
#if defined(__aarch64__)
            if (type == R_AARCH64_RELATIVE) { *slot = bias + (uint64_t)r->r_addend; continue; }
            if (type == R_AARCH64_IRELATIVE) {
                uint64_t (*fn)(void) = (uint64_t (*)(void))(uintptr_t)(bias + (uint64_t)r->r_addend);
                *slot = (uint64_t)(uintptr_t)fn();
                continue;
            }
#elif defined(__x86_64__)
            if (type == R_X86_64_RELATIVE) { *slot = bias + (uint64_t)r->r_addend; continue; }
            if (type == R_X86_64_IRELATIVE) {
                uint64_t (*fn)(void) = (uint64_t (*)(void))(uintptr_t)(bias + (uint64_t)r->r_addend);
                *slot = (uint64_t)(uintptr_t)fn();
                continue;
            }
#endif
            continue;
        }
        return 0;
    }
    return 0;
}

static uint64_t g_bias_dbg;
static void segv_dbg(int sig, siginfo_t *si, void *uc)
{
    (void)sig; (void)uc;
    char b[160];
    uintptr_t a = (uintptr_t)(si ? si->si_addr : 0);
    snprintf(b, sizeof b, "[dbg] SIGSEGV addr=%#lx off=%#lx\n",
             (unsigned long)a, (unsigned long)(a - g_bias_dbg));
    ssize_t w = write(2, b, strlen(b));
    (void)w;
    _exit(90);
}

static void jump_to(uint64_t sp, uint64_t entry)
{
#if defined(__aarch64__)
    __asm__ volatile("mov sp, %0\n\tbr %1\n\t" :: "r"(sp), "r"(entry) : "memory");
#elif defined(__x86_64__)
    __asm__ volatile("mov %0, %%rsp\n\tjmp *%1\n\t" :: "r"(sp), "r"(entry) : "memory");
#else
    (void)sp; (void)entry;
#endif
}

static uint64_t auxv_of(uint64_t key)
{
    FILE *f = fopen("/proc/self/auxv", "rb");
    if (!f) return 0;
    uint64_t kv[2];
    uint64_t v = 0;
    while (fread(kv, sizeof(uint64_t), 2, f) == 2) {
        if (kv[0] == key) { v = kv[1]; break; }
        if (kv[0] == AT_NULL) break;
    }
    fclose(f);
    return v;
}

/* 返回不回来；失败返回负数 */
int memexec(const char *path, char *const argv[], char *const envp[])
{
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -errno;
    struct stat st;
    if (fstat(fd, &st) != 0) { close(fd); return -errno; }
    size_t len = (size_t)st.st_size;
    if (len < sizeof(Elf64_Ehdr)) { close(fd); return -ENOEXEC; }
    unsigned char *img = (unsigned char *)malloc(len);
    if (!img) { close(fd); return -ENOMEM; }
    size_t got = 0;
    while (got < len) {
        ssize_t r = read(fd, img + got, len - got);
        if (r <= 0) break;
        got += (size_t)r;
    }
    close(fd);
    if (got != len) { free(img); return -EIO; }

    const Elf64_Ehdr *eh = (const Elf64_Ehdr *)img;
    if (getenv("MEMEXEC_DBG")) fprintf(stderr, "[dbg] read %zu type=%d phnum=%d\n", len, eh->e_type, eh->e_phnum);
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0) { free(img); return -ENOEXEC; }
    if (eh->e_ident[EI_CLASS] != ELFCLASS64) { free(img); return -ENOEXEC; }
    if (eh->e_type == ET_DYN && eh->e_phnum == 0) { free(img); return -ENOEXEC; }

    /* 有 INTERP 段 = 动态链接的程序，需要 linker64，这里不做 */
    for (int i = 0; i < eh->e_phnum; i++) {
        const Elf64_Phdr *ph = (const Elf64_Phdr *)(img + eh->e_phoff + (size_t)i * eh->e_phentsize);
        if (ph->p_type == PT_INTERP) { free(img); return -ENOTSUP; }
    }

    uint64_t bias = 0;
    uint64_t lo = 0, hi = 0;
    if (eh->e_type == ET_DYN) {
        /* 找一个空档放它 */
        uint64_t span = page_up(0x2000000);
        void *hint = mmap(NULL, span, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (hint == MAP_FAILED) { free(img); return -ENOMEM; }
        munmap(hint, span);
        bias = (uint64_t)hint;
    }
    if (getenv("MEMEXEC_DBG")) fprintf(stderr, "[dbg] bias=%#lx\n", (unsigned long)bias);
    if (map_segments(img, len, eh, bias, &lo, &hi) != 0) { free(img); return -ENOMEM; }
    if (getenv("MEMEXEC_DBG")) fprintf(stderr, "[dbg] mapped %#lx-%#lx\n", (unsigned long)lo, (unsigned long)hi);
    apply_relocs(img, eh, bias);
    if (getenv("MEMEXEC_DBG")) fprintf(stderr, "[dbg] relocs done\n");
    protect_segments(img, eh, bias);
    if (getenv("MEMEXEC_DBG")) fprintf(stderr, "[dbg] protected\n");

    /* 栈：从高到低排字符串 → auxv → envp → argv → argc */
    unsigned char *stk = (unsigned char *)mmap(NULL, STACK_SIZE, PROT_READ | PROT_WRITE,
                                               MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (stk == MAP_FAILED) { free(img); return -ENOMEM; }
    uint64_t top = (uint64_t)(uintptr_t)(stk + STACK_SIZE) - 256;   /* 留点余量 */

    int envc = 0, argc = 0;
    while (envp && envp[envc]) envc++;
    while (argv && argv[argc]) argc++;

    uint64_t *env_ptrs = (uint64_t *)alloca(sizeof(uint64_t) * (size_t)(envc + 1));
    uint64_t *arg_ptrs = (uint64_t *)alloca(sizeof(uint64_t) * (size_t)(argc + 1));

    /* 字符串 */
    for (int i = envc - 1; i >= 0; i--) {
        size_t n = strlen(envp[i]) + 1;
        top -= n;
        memcpy((void *)(uintptr_t)top, envp[i], n);
        env_ptrs[i] = top;
    }
    for (int i = argc - 1; i >= 0; i--) {
        size_t n = strlen(argv[i]) + 1;
        top -= n;
        memcpy((void *)(uintptr_t)top, argv[i], n);
        arg_ptrs[i] = top;
    }
    /* 随机数给栈保护用 */
    uint64_t rnd = top - 16;
    for (int i = 0; i < 16; i++) ((unsigned char *)(uintptr_t)rnd)[i] = (unsigned char)(rand() & 0xff);

    /* AT_PLATFORM 要一个真字符串，glibc 拿它挑 ifunc 实现 */
#if defined(__aarch64__)
    const char *plat = "aarch64";
#elif defined(__x86_64__)
    const char *plat = "x86_64";
#else
    const char *plat = "unknown";
#endif
    size_t platlen = strlen(plat) + 1;
    top = rnd - platlen;
    memcpy((void *)(uintptr_t)top, plat, platlen);
    uint64_t plat_addr = top;

    struct { uint64_t k, v; } aux[] = {
        { AT_PAGESZ, (uint64_t)sysconf(_SC_PAGESIZE) },
        { AT_SYSINFO_EHDR, auxv_of(AT_SYSINFO_EHDR) },
        { AT_HWCAP, auxv_of(AT_HWCAP) },
        { AT_HWCAP2, auxv_of(AT_HWCAP2) },
        { AT_CLKTCK, 100 },
        { AT_UID, (uint64_t)getuid() },
        { AT_EUID, (uint64_t)geteuid() },
        { AT_GID, (uint64_t)getgid() },
        { AT_EGID, (uint64_t)getegid() },
        { AT_SECURE, 0 },
        { AT_RANDOM, rnd },
        { AT_PLATFORM, plat_addr },
        { AT_BASE, 0 },
        { AT_ENTRY, bias + eh->e_entry },
        { AT_PHDR, phdr_vaddr(img, eh, bias) },
        { AT_PHNUM, eh->e_phnum },
        { AT_PHENT, eh->e_phentsize },
        { AT_EXECFN, arg_ptrs[0] ? arg_ptrs[0] : 0 },
        { AT_NULL, 0 },
    };
    int naux = (int)(sizeof aux / sizeof aux[0]);

    uint64_t sp = top;
    sp -= (uint64_t)naux * 16;
    memcpy((void *)(uintptr_t)sp, aux, (size_t)naux * 16);
    sp &= ~(uint64_t)15;

    /* 布局（从高到低）：auxv / envp[..] NULL / [padding] / argv[..] NULL / argc
     * ABI 要求进 entry 时 argc 的地址 16 字节对齐，所以 padding 只能插在
     * envp 区与 argv 区之间——那里两边都有 NULL 收尾，挪动是安全的。 */
    sp -= 8; *(uint64_t *)(uintptr_t)sp = 0;              /* envp NULL */
    for (int i = envc - 1; i >= 0; i--) { sp -= 8; *(uint64_t *)(uintptr_t)sp = env_ptrs[i]; }

    uint64_t need = (uint64_t)(argc + 2) * 8;             /* argv[0..] + NULL + argc */
    uint64_t pad = ((sp - need) & 15) ? 8 : 0;
    sp -= pad;
    sp -= 8; *(uint64_t *)(uintptr_t)sp = 0;              /* argv NULL */
    for (int i = argc - 1; i >= 0; i--) { sp -= 8; *(uint64_t *)(uintptr_t)sp = arg_ptrs[i]; }
    sp -= 8; *(uint64_t *)(uintptr_t)sp = (uint64_t)argc;

    uint64_t entry = eh->e_entry;
    if (eh->e_type == ET_DYN) entry += bias;
    if (getenv("MEMEXEC_DBG")) {
        fprintf(stderr, "[dbg] e_type=%d bias=%#lx entry=%#lx sp=%#lx argc=%d envc=%d\n",
                eh->e_type, (unsigned long)bias, (unsigned long)entry,
                (unsigned long)sp, argc, envc);
        for (int i = 0; i < naux; i++)
            fprintf(stderr, "[dbg] aux %lx = %lx\n", (unsigned long)aux[i].k,
                    (unsigned long)aux[i].v);
    }
    if (getenv("MEMEXEC_TRAP")) {
        g_bias_dbg = bias;
        struct sigaction sa;
        memset(&sa, 0, sizeof sa);
        sa.sa_sigaction = segv_dbg;
        sa.sa_flags = SA_SIGINFO;
        sigaction(SIGSEGV, &sa, NULL);
        sigaction(SIGBUS, &sa, NULL);
    }
    free(img);
    jump_to(sp, entry);
    return -1;
}

#ifdef MEMEXEC_CLI
int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: memexec <程序> [参数...]\n");
        return 2;
    }
    int rc = memexec(argv[1], argv + 1, environ);
    fprintf(stderr, "memexec: 起不来 %s: %s (%d)\n", argv[1], strerror(-rc), rc);
    return 1;
}
#endif