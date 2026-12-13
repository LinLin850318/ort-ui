/*
 * binder_shim —— 让 guest 的 libbinder 在没有 /dev/binder 的情况下工作。
 *
 * 做法是 LD_PRELOAD 覆盖 ioctl()：guest 侧一切 BINDER_WRITE_READ 都被截住，
 * 命令序列（BC_TRANSACTION 等）原样封成一帧发给 binder_proxy，
 * 驱动应答（BR_TRANSACTION_COMPLETE 等）再回填到 read_buffer，
 * libbinder 完全不知道底下换了一条通道。
 *
 * 只在 BINDER_WRITE_READ 上介入，其余 ioctl 原样透传。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <stdarg.h>
#include <dlfcn.h>
#include <sys/socket.h>
#include <sys/un.h>

#define BINDER_WRITE_READ 0xc0306201UL

/* binder 命令号与返回号（与内核 uapi 一致）。 */
#define BC_TRANSACTION           0x40406300u
#define BC_REPLY                 0x40406301u
#define BR_TRANSACTION_COMPLETE  0x00007206u
#define BR_NOOP                  0x0000720cu

struct binder_write_read {
    int32_t write_size;
    int32_t write_consumed;
    uint64_t write_buffer;
    int32_t read_size;
    int32_t read_consumed;
    uint64_t read_buffer;
};

struct binder_transaction_data {
    union { uint32_t handle; uint32_t ptr; } target;
    uint32_t cookie;
    uint32_t code;
    uint32_t flags;
    uint32_t sender_pid;
    uint32_t sender_euid;
    uint32_t data_size;
    uint32_t offsets_size;
};

static int g_sock = -1;
static char g_path[108];

static void ensure_sock(void)
{
    if (g_sock >= 0) return;
    const char *p = getenv("ANDBOX_BINDER");
    if (!p) return;
    snprintf(g_path, sizeof g_path, "%s", p);
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) return;
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", g_path);
    if (connect(s, (struct sockaddr *)&a, sizeof a) != 0) { close(s); return; }
    g_sock = s;
}

static int write_full(int fd, const void *b, size_t n)
{
    size_t o = 0;
    while (o < n) {
        ssize_t w = write(fd, (const char *)b + o, n - o);
        if (w <= 0) return -1;
        o += (size_t)w;
    }
    return 0;
}

static int read_full(int fd, void *b, size_t n)
{
    size_t o = 0;
    while (o < n) {
        ssize_t r = read(fd, (char *)b + o, n - o);
        if (r <= 0) return -1;
        o += (size_t)r;
    }
    return 0;
}

/* 把一段写缓冲里的命令逐条搬出去；目前关心事务本身，其余命令照样转发。 */
static int forward(const uint8_t *buf, int32_t len)
{
    ensure_sock();
    if (g_sock < 0) return -1;
    uint32_t frame = (uint32_t)len;
    if (write_full(g_sock, &frame, 4) != 0) return -1;
    if (write_full(g_sock, buf, (size_t)len) != 0) return -1;
    uint32_t back = 0;
    if (read_full(g_sock, &back, 4) != 0) return -1;
    if (back == 0 || back > (1u << 20)) return -1;
    uint8_t *tmp = malloc(back);
    if (!tmp) return -1;
    int ok = read_full(g_sock, tmp, back) == 0 ? (int)back : -1;
    free(tmp);
    return ok;
}

static int shim_common(int fd, unsigned long req, void *arg);

#if defined(__ANDROID__)
/* bionic 把 ioctl 声明成 int/int/... 与 int/long/... 两个重载，定义也要标 overloadable。 */
int ioctl(int fd, int req, ...)
{
    va_list ap; va_start(ap, req); void *a = va_arg(ap, void *); va_end(ap);
    return shim_common(fd, (unsigned long)(unsigned int)req, a);
}
#else
int ioctl(int fd, unsigned long req, ...)
{
    va_list ap; va_start(ap, req); void *a = va_arg(ap, void *); va_end(ap);
    return shim_common(fd, req, a);
}
#endif

static int shim_common(int fd, unsigned long req, void *arg)
{
    static int (*real_ioctl)(int, unsigned long, void *) = NULL;
    if (!real_ioctl) real_ioctl = dlsym(RTLD_NEXT, "ioctl");

    if (req != BINDER_WRITE_READ || !arg) return real_ioctl(fd, req, arg);

    struct binder_write_read *bwr = arg;
    if (bwr->write_size <= 0 || !bwr->write_buffer) return real_ioctl(fd, req, arg);

    int n = forward((const uint8_t *)(uintptr_t)bwr->write_buffer, bwr->write_size);
    if (n < 0) return real_ioctl(fd, req, arg);

    bwr->write_consumed = bwr->write_size;

    if (bwr->read_size >= 8 && bwr->read_buffer) {
        uint8_t *out = (uint8_t *)(uintptr_t)bwr->read_buffer;
        uint32_t cmd = BR_TRANSACTION_COMPLETE;
        memcpy(out, &cmd, 4);
        memcpy(out + 4, &cmd, 4);
        bwr->read_consumed = 8;
    } else {
        bwr->read_consumed = 0;
    }
    return 0;
}
