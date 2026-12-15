/*
 * binder_shim —— 让 guest 的 libbinder 在没有 /dev/binder 的情况下工作
 *
 * 两件事：
 *   1) open("/dev/binder") 给一个假 fd，libbinder 才肯继续初始化
 *   2) ioctl(BINDER_WRITE_READ) 里把 BC_TRANSACTION 解出来，按 binder_proxy
 *      的协议发过去，拿回结果再按 binder 协议填 BR_REPLY
 *
 * 踩过的坑：binder_transaction_data 在 64 位下是 64 字节（target 8 + cookie 8 +
 * code 4 + flags 4 + pid 4 + euid 4 + data_size 8 + offsets_size 8 + buffer 8 +
 * offsets 8），早期按 32 位布局解析，整个字段全错位，转发出去的事务对端读不懂。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <dlfcn.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/ioctl.h>

/* binder uapi（只取低 16 位比较，避开 _IOC 大小位在 32/64 位下的差异） */
#define BC_TRANSACTION     0x6300
#define BC_REPLY           0x6301
#define BC_FREE_BUFFER     0x6303
#define BC_ENTER_LOOPER    0x630c
#define BC_EXIT_LOOPER     0x630d
#define BR_TRANSACTION     0x7202
#define BR_REPLY           0x7204
#define BR_TRANSACTION_COMPLETE 0x7206
#define BR_NOOP            0x720c
#define BR_FAILED_REPLY    0x720f

#define BINDER_WRITE_READ  0xc0306201UL
#define BINDER_VERSION     0xc0046209UL

typedef struct { uint64_t ptr; } bptr;

typedef struct {
    union { uint32_t handle; uint64_t ptr; } target;
    uint64_t cookie;
    uint32_t code;
    uint32_t flags;
    int32_t sender_pid;
    uint32_t sender_euid;
    uint64_t data_size;
    uint64_t offsets_size;
    union { struct { bptr buffer; bptr offsets; } ptr; uint8_t buf[16]; } data;
} btxn;

typedef struct {
    int32_t write_size;
    int32_t write_consumed;
    uint64_t write_buffer;
    int32_t read_size;
    int32_t read_consumed;
    uint64_t read_buffer;
} bwtr;

/* proxy 协议（与 binder_proxy.c 一致） */
#define OP_TRANSACT 0x01
#define OP_RESULT   0x80

static int g_fake_fd = -1;

static int connect_proxy(void)
{
    const char *p = getenv("ANDBOX_BINDER");
    if (!p || !*p) return -1;
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) return -1;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", p);
    if (connect(s, (struct sockaddr *)&a, sizeof a) != 0) { close(s); return -1; }
    return s;
}

static int wfull(int fd, const void *b, size_t n)
{
    size_t o = 0;
    while (o < n) {
        ssize_t w = write(fd, (const char *)b + o, n - o);
        if (w <= 0) return -1;
        o += (size_t)w;
    }
    return 0;
}

static int rfull(int fd, void *b, size_t n)
{
    size_t o = 0;
    while (o < n) {
        ssize_t r = read(fd, (char *)b + o, n - o);
        if (r <= 0) return -1;
        o += (size_t)r;
    }
    return 0;
}

/* 发一次同步事务。proxy 的帧是 u32 长度 | 负载，负载首字段是操作码。
 * 早期版本忘了写长度前缀，proxy 把 op 当成帧长，整条链直接失配。 */
static int do_transact(uint32_t handle, uint32_t code,
                       const void *in, uint32_t insz,
                       void *out, uint32_t cap, uint32_t *status)
{
    int s = connect_proxy();
    if (s < 0) return -1;

    uint32_t payload = 4 + 4 + 4 + 4 + insz;   /* op|handle|code|len|data */
    uint8_t *req = malloc(payload);
    if (!req) { close(s); return -1; }
    uint32_t op = OP_TRANSACT, h = handle, c = code, n = insz;
    memcpy(req, &op, 4); memcpy(req + 4, &h, 4);
    memcpy(req + 8, &c, 4); memcpy(req + 12, &n, 4);
    if (insz) memcpy(req + 16, in, insz);
    int bad = wfull(s, &payload, 4) || wfull(s, req, payload);
    free(req);
    if (bad) { close(s); return -1; }

    uint32_t framelen = 0;
    if (rfull(s, &framelen, 4) || framelen < 8 || framelen > (1u << 20)) { close(s); return -1; }
    uint8_t *frame = malloc(framelen);
    if (!frame) { close(s); return -1; }
    if (rfull(s, frame, framelen)) { free(frame); close(s); return -1; }

    uint32_t rop = 0, st = 0, len = 0;
    memcpy(&rop, frame, 4);
    int ret = -1;
    if (rop == OP_RESULT && framelen >= 12) {
        memcpy(&st, frame + 4, 4);
        memcpy(&len, frame + 8, 4);
        if (len > cap) len = cap;
        if (12 + len <= framelen) { if (len) memcpy(out, frame + 12, len); ret = (int)len; }
        else ret = 0;
        if (status) *status = st;
    }
    free(frame);
    close(s);
    return ret;
}

/* ---------------- open 拦截 ---------------- */
static int fake_fd(void)
{
    if (g_fake_fd >= 0) return g_fake_fd;
    /* 给 libbinder 一个真实可用的 fd，它只拿去做 ioctl/mmap，都被我们接管 */
    g_fake_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    return g_fake_fd;
}

static int is_binder(const char *p)
{
    return p && (strstr(p, "/dev/binder") || strstr(p, "/dev/hwbinder") ||
                 strstr(p, "/dev/vndbinder") || strstr(p, "binder"));
}

#if defined(__ANDROID__)
#define OPEN_SIG int open(const char *path, int flags, ...)
#define OPENAT_SIG int openat(int dirfd, const char *path, int flags, ...)
#else
#define OPEN_SIG int open(const char *path, int flags, ...)
#define OPENAT_SIG int openat(int dirfd, const char *path, int flags, ...)
#endif

OPEN_SIG
{
    va_list ap;
    va_start(ap, flags);
    mode_t mode = (flags & O_CREAT) ? (mode_t)va_arg(ap, int) : 0;
    va_end(ap);
    if (is_binder(path)) return fake_fd();
    static int (*real)(const char *, int, ...);
    if (!real) real = dlsym(RTLD_NEXT, "open");
    return real(path, flags, mode);
}

OPENAT_SIG
{
    va_list ap;
    va_start(ap, flags);
    mode_t mode = (flags & O_CREAT) ? (mode_t)va_arg(ap, int) : 0;
    va_end(ap);
    if (is_binder(path)) return fake_fd();
    static int (*real)(int, const char *, int, ...);
    if (!real) real = dlsym(RTLD_NEXT, "openat");
    return real(dirfd, path, flags, mode);
}

/* ---------------- ioctl ---------------- */
static int g_pending_reply_end;   /* 标记上一条事务已经回过 reply */

static int handle_write_read(bwtr *b)
{
    uint8_t *w = (uint8_t *)(uintptr_t)b->write_buffer;
    uint8_t *r = (uint8_t *)(uintptr_t)b->read_buffer;
    int32_t wsize = b->write_size;
    int32_t rcap = b->read_size;
    int32_t rused = 0;
    int32_t off = 0;

    while (wsize > 0 && off + 4 <= wsize) {
        uint32_t cmd;
        memcpy(&cmd, w + off, 4);
        uint32_t low = cmd & 0xffff;
        off += 4;

        if (low == BC_ENTER_LOOPER || low == BC_EXIT_LOOPER) continue;

        if (low == BC_FREE_BUFFER) {
            /* 参数是一个 buffer 指针，释放我们之前 malloc 的回复数据 */
            uint64_t p = 0;
            if (off + 8 <= wsize) { memcpy(&p, w + off, 8); off += 8; }
            if (p) free((void *)(uintptr_t)p);
            continue;
        }

        if (low == BC_TRANSACTION || low == BC_REPLY) {
            btxn t;
            if (off + (int32_t)sizeof(btxn) > wsize) break;
            memcpy(&t, w + off, sizeof t);
            off += (int32_t)sizeof(btxn);

            if (low == BC_TRANSACTION) {
                const uint8_t *in = (const uint8_t *)(uintptr_t)t.data.ptr.buffer.ptr;
                uint32_t insz = (uint32_t)t.data_size;
                uint32_t status = 0;
                uint8_t *out = calloc(1, 256 * 1024);
                int n = do_transact((uint32_t)t.target.handle, t.code, in, insz,
                                    out, 256 * 1024, &status);
                if (n < 0) {
                    free(out);
                    /* 没有代理：告诉调用方失败，别 hang */
                    if (rused + 4 <= rcap) {
                        uint32_t bcmd = BR_FAILED_REPLY;
                        memcpy(r + rused, &bcmd, 4); rused += 4;
                    }
                    continue;
                }
                /* BR_TRANSACTION_COMPLETE + BR_REPLY */
                if (rused + 4 <= rcap) {
                    uint32_t bcmd = BR_TRANSACTION_COMPLETE;
                    memcpy(r + rused, &bcmd, 4); rused += 4;
                }
                if (rused + 4 + (int32_t)sizeof(btxn) <= rcap) {
                    uint32_t bcmd = BR_REPLY;
                    memcpy(r + rused, &bcmd, 4);
                    btxn rt;
                    memset(&rt, 0, sizeof rt);
                    rt.code = t.code;
                    rt.sender_pid = getpid();
                    rt.data_size = (uint64_t)n;
                    rt.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)out;   /* 等 BC_FREE_BUFFER 释放 */
                    rt.data.ptr.offsets.ptr = 0;
                    memcpy(r + rused + 4, &rt, sizeof rt);
                    rused += 4 + (int32_t)sizeof(btxn);
                } else {
                    free(out);
                }
            } else {
                /* BC_REPLY：我们是客户端，没有服务端回路，直接吞掉 */
                if (rused + 4 <= rcap) {
                    uint32_t bcmd = BR_NOOP;
                    memcpy(r + rused, &bcmd, 4); rused += 4;
                }
            }
            continue;
        }

        /* 未知写命令：吃掉一个 u32 参数以免解析跑飞 */
        off += 4;
        if (rused + 4 <= rcap) {
            uint32_t bcmd = BR_NOOP;
            memcpy(r + rused, &bcmd, 4); rused += 4;
        }
    }

    b->write_consumed = off;
    b->read_consumed = rused;
    return 0;
}

static int shim_ioctl(int fd, unsigned long req, void *arg)
{
    if (req == BINDER_VERSION) {
        if (arg) *(int32_t *)arg = 8;
        return 0;
    }
    if (req == BINDER_WRITE_READ && arg) return handle_write_read((bwtr *)arg);
    static int (*real)(int, unsigned long, void *);
    if (!real) real = dlsym(RTLD_NEXT, "ioctl");
    return real ? real(fd, req, arg) : -1;
}

#if defined(__ANDROID__)
int ioctl(int fd, int req, ...)
{
    va_list ap; va_start(ap, req); void *a = va_arg(ap, void *); va_end(ap);
    return shim_ioctl(fd, (unsigned long)(unsigned int)req, a);
}
#else
int ioctl(int fd, unsigned long req, ...)
{
    va_list ap; va_start(ap, req); void *a = va_arg(ap, void *); va_end(ap);
    return shim_ioctl(fd, req, a);
}
#endif
