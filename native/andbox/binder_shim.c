/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * binder_shim —— 让 guest 的 libbinder 在没有 /dev/binder 的情况下工作
 *
 * 三件事：
 *   1) open("/dev/binder") 给一个假 fd，libbinder 才肯继续初始化
 *   2) ioctl(BINDER_WRITE_READ) 里把 BC_TRANSACTION 解出来，走 binder_bus 发出去，
 *      拿回结果再按 binder 协议填 BR_TRANSACTION_COMPLETE / BR_REPLY
 *   3) 服务端：BC_ENTER_LOOPER 的线程在 read 侧阻塞等事务，收到就填 BR_TRANSACTION，
 *      BC_REPLY 再顺着同一个事务号回到客户端
 *
 * 之前只有 (1)(2) 的「客户端」半截，服务端根本没有回程：SurfaceFlinger 和 zygote
 * 都是服务端，BC_ENTER_LOOPER 之后拿不到 BR_TRANSACTION，就永远停在 looper 里。
 * 现在两端都在，事务号（seq）由总线分配，应答能准确回到发起它的那个进程。
 *
 * 协议见 binder_bus.c 顶部注释；客户端与总线共用同一份帧格式。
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
#include <pthread.h>
#include <time.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>

/* binder uapi（只取低 16 位比较，避开 _IOC 大小位在 32/64 位下的差异） */
#define BC_TRANSACTION     0x6300
#define BC_REPLY           0x6301
#define BC_FREE_BUFFER     0x6303
#define BC_ACQUIRE         0x6305
#define BC_RELEASE         0x6306
#define BC_INCREFS         0x6307
#define BC_DECREFS         0x6308
#define BC_ENTER_LOOPER    0x630c
#define BC_EXIT_LOOPER     0x630d
#define BC_REQUEST_DEATH_NOTIFICATION   0x630e
#define BC_CLEAR_DEATH_NOTIFICATION     0x630f
#define BR_TRANSACTION     0x7202
#define BR_REPLY           0x7204
#define BR_TRANSACTION_COMPLETE 0x7206
#define BR_NOOP            0x720c
#define BR_FAILED_REPLY    0x720f

#define BINDER_WRITE_READ  0xc0306201UL
#define BINDER_VERSION     0xc0046209UL

#define TF_ONE_WAY 0x01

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

/* ---------------- 总线协议（与 binder_bus.c 一致） ---------------- */
#define T_HELLO    1
#define T_WELCOME  2
#define T_REGISTER 3
#define T_ACK      4
#define T_LOOKUP   5
#define T_TRANSACT 6
#define T_REPLY    7
#define T_INCOMING 8
#define T_RESULT   9

#define MAX_FRAME (1u << 20)

static int g_sock = -1;
static int g_fake_fd = -1;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cv = PTHREAD_COND_INITIALIZER;
static int g_conn_ok;
static uint64_t g_seq = 1;
static int g_looper_threads;

__thread int t_is_looper;
__thread uint64_t t_cur_seq;   /* 当前线程正在处理的服务端事务号，BC_REPLY 用 */

struct waiter {
    uint64_t seq;
    int done;
    uint32_t status;
    uint32_t dlen;
    uint8_t *data;
    struct waiter *next;
};
static struct waiter *g_waiters;

struct incoming {
    uint64_t seq;
    uint32_t code;
    uint32_t flags;
    uint32_t dlen;
    uint8_t *data;
    struct incoming *next;
};
static struct incoming *g_inq_head, *g_inq_tail;

static int g_ack_ready;
static uint32_t g_ack_handle;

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

static int send_frame(int fd, uint8_t type, const void *payload, uint32_t n)
{
    uint32_t len = 1 + n;
    uint8_t head[5];
    memcpy(head, &len, 4);
    head[4] = type;
    if (wfull(fd, head, 5) != 0) return -1;
    if (n) return wfull(fd, payload, n);
    return 0;
}

static void *reader_main(void *arg)
{
    int fd = (int)(intptr_t)arg;
    for (;;) {
        uint32_t len;
        if (rfull(fd, &len, 4) != 0 || len == 0 || len > MAX_FRAME) break;
        uint8_t *buf = malloc(len);
        if (!buf || rfull(fd, buf, len) != 0) { free(buf); break; }
        uint8_t type = buf[0];
        const uint8_t *p = buf + 1;
        uint32_t rest = len - 1;

        pthread_mutex_lock(&g_lock);
        if (type == T_INCOMING && rest >= 20) {
            struct incoming *in = calloc(1, sizeof *in);
            if (in) {
                memcpy(&in->seq, p, 8);
                memcpy(&in->code, p + 8, 4);
                memcpy(&in->flags, p + 12, 4);
                memcpy(&in->dlen, p + 16, 4);
                if (in->dlen > rest - 20) in->dlen = rest - 20;
                if (in->dlen) {
                    in->data = malloc(in->dlen);
                    if (in->data) memcpy(in->data, p + 20, in->dlen);
                    else in->dlen = 0;
                }
                in->next = NULL;
                if (g_inq_tail) g_inq_tail->next = in; else g_inq_head = in;
                g_inq_tail = in;
            }
        } else if (type == T_RESULT && rest >= 16) {
            uint64_t seq;
            uint32_t status, dlen;
            memcpy(&seq, p, 8);
            memcpy(&status, p + 8, 4);
            memcpy(&dlen, p + 12, 4);
            if (dlen > rest - 16) dlen = rest - 16;
            for (struct waiter *w = g_waiters; w; w = w->next) {
                if (w->seq != seq || w->done) continue;
                w->status = status;
                w->dlen = dlen;
                if (dlen) {
                    w->data = malloc(dlen);
                    if (w->data) memcpy(w->data, p + 16, dlen);
                    else w->dlen = 0;
                }
                w->done = 1;
                break;
            }
        } else if (type == T_ACK && rest >= 4) {
            memcpy(&g_ack_handle, p, 4);
            g_ack_ready = 1;
        }
        pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_lock);
        free(buf);
    }
    pthread_mutex_lock(&g_lock);
    g_conn_ok = 0;
    g_sock = -1;
    pthread_cond_broadcast(&g_cv);
    pthread_mutex_unlock(&g_lock);
    return NULL;
}

static int connect_bus(void)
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

/* 连接 + 打招呼。失败返回 -1，调用方按「没有 binder」处理，不假装成功。 */
static int ensure_conn(void)
{
    if (g_conn_ok) return g_sock;
    int s = connect_bus();
    if (s < 0) return -1;
    uint32_t pid = (uint32_t)getpid();
    if (send_frame(s, T_HELLO, &pid, 4) != 0) { close(s); return -1; }

    pthread_t th;
    if (pthread_create(&th, NULL, reader_main, (void *)(intptr_t)s) != 0) {
        close(s);
        return -1;
    }
    pthread_detach(th);
    g_conn_ok = 1;
    g_sock = s;
    return s;
}

/* 同步请求-应答（REGISTER / LOOKUP）：同一时刻只有一个，串行即可 */
static uint32_t bus_request(uint8_t type, const char *name)
{
    int s = ensure_conn();
    if (s < 0) return 0;
    uint16_t nl = (uint16_t)strlen(name);
    uint8_t buf[256];
    if (nl > 200) return 0;
    memcpy(buf, &nl, 2);
    memcpy(buf + 2, name, nl);
    pthread_mutex_lock(&g_lock);
    g_ack_ready = 0;
    pthread_mutex_unlock(&g_lock);
    if (send_frame(s, type, buf, (uint32_t)(2 + nl)) != 0) return 0;

    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += 5;
    pthread_mutex_lock(&g_lock);
    while (!g_ack_ready && g_conn_ok) {
        if (pthread_cond_timedwait(&g_cv, &g_lock, &ts) == ETIMEDOUT) break;
    }
    uint32_t h = g_ack_ready ? g_ack_handle : 0;
    pthread_mutex_unlock(&g_lock);
    return h;
}

/* 一次同步事务。返回 0 成功（out/outsz 有效），非 0 是错误码。 */
static uint32_t bus_transact(uint32_t target, uint32_t code, uint32_t flags,
                             const void *in, uint32_t insz,
                             uint8_t **out, uint32_t *outsz)
{
    int s = ensure_conn();
    if (s < 0) return (uint32_t)-ENOTCONN;

    struct waiter w;
    memset(&w, 0, sizeof w);
    pthread_mutex_lock(&g_lock);
    w.seq = g_seq++;
    if (g_seq == 0) g_seq = 1;
    w.next = g_waiters;
    g_waiters = &w;
    pthread_mutex_unlock(&g_lock);

    uint32_t bodylen = 24 + insz;
    uint8_t *body = malloc(bodylen);
    if (!body) return (uint32_t)-ENOMEM;
    memcpy(body, &w.seq, 8);
    memcpy(body + 8, &target, 4);
    memcpy(body + 12, &code, 4);
    memcpy(body + 16, &flags, 4);
    memcpy(body + 20, &insz, 4);
    if (insz) memcpy(body + 24, in, insz);
    int bad = send_frame(s, T_TRANSACT, body, bodylen);
    free(body);

    pthread_mutex_lock(&g_lock);
    if (bad) {
        for (struct waiter **pp = &g_waiters; *pp; pp = &(*pp)->next) {
            if (*pp == &w) { *pp = w.next; break; }
        }
        pthread_mutex_unlock(&g_lock);
        return (uint32_t)-EIO;
    }
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += 60;   /* 服务端真卡死时客户端要能出错，不能永久挂住 */
    while (!w.done) {
        if (pthread_cond_timedwait(&g_cv, &g_lock, &ts) == ETIMEDOUT) break;
        if (!g_conn_ok) break;
    }
    for (struct waiter **pp = &g_waiters; *pp; pp = &(*pp)->next) {
        if (*pp == &w) { *pp = w.next; break; }
    }
    int done = w.done;
    uint32_t status = w.done ? w.status : (uint32_t)-ETIMEDOUT;
    pthread_mutex_unlock(&g_lock);

    if (!done || status != 0) { free(w.data); return status; }
    *out = w.data;
    *outsz = w.dlen;
    return 0;
}

/* ---------------- servicemanager 转发 ----------------
 * handle 0 就是 servicemanager。容器里不必真起一个 servicemanager 进程，
 * getService(1) / checkService(2) / addService(3) 这三个事务码直接对总线做。
 */
static int parcel_read_string16(const uint8_t *d, size_t n, size_t *off, char *name, size_t cap)
{
    if (*off + 4 > n) return 0;
    int32_t len;
    memcpy(&len, d + *off, 4);
    *off += 4;
    if (len <= 0) return 0;
    size_t bytes = (size_t)len * 2;
    if (*off + bytes > n) return 0;
    size_t k = 0;
    for (size_t i = 0; i < (size_t)len && k + 1 < cap; i++) {
        uint16_t c;
        memcpy(&c, d + *off + i * 2, 2);
        if (c == 0) break;
        name[k++] = (char)c;
    }
    name[k] = 0;
    *off += bytes;
    return 1;
}

static uint32_t sm_dispatch(uint32_t code, const uint8_t *in, uint32_t insz,
                            uint8_t **outp, uint32_t *outsz)
{
    char name[256] = {0};
    size_t off = 0;
    switch (code) {
    case 1:    /* getService */
    case 2: {  /* checkService */
        if (!parcel_read_string16(in, insz, &off, name, sizeof name)) return (uint32_t)-EINVAL;
        uint32_t h = bus_request(T_LOOKUP, name);
        uint8_t *out = calloc(1, 64);
        uint32_t sz = 0;
        if (!out) return (uint32_t)-ENOMEM;
        int32_t status = 0;
        memcpy(out + sz, &status, 4); sz += 4;
        /* flat_binder_object：type=BINDER_TYPE_BINDER，handle 在偏移 12 */
        uint32_t type = 0x73626962u, flags = 0x7f | 0x100;
        uint64_t binder = 0, cookie = 0;
        memcpy(out + sz, &type, 4); sz += 4;
        memcpy(out + sz, &flags, 4); sz += 4;
        memcpy(out + sz, &binder, 8); sz += 8;
        memcpy(out + sz, &cookie, 8); sz += 8;
        memcpy(out + sz, &h, 4); sz += 4;
        *outp = out;
        *outsz = sz;
        return 0;
    }
    case 3: {  /* addService(name, binder, allowIsolated, dumpPriority) */
        if (!parcel_read_string16(in, insz, &off, name, sizeof name)) return (uint32_t)-EINVAL;
        uint32_t h = bus_request(T_REGISTER, name);
        uint8_t *out = calloc(1, 16);
        uint32_t sz = 0;
        if (!out) return (uint32_t)-ENOMEM;
        int32_t status = h ? 0 : -22;
        memcpy(out + sz, &status, 4); sz += 4;
        *outp = out;
        *outsz = sz;
        return 0;
    }
    default:
        return (uint32_t)-EINVAL;
    }
}

/* ---------------- open 拦截 ---------------- */
static int fake_fd(void)
{
    if (g_fake_fd >= 0) return g_fake_fd;
    /* 必须走 syscall：这个函数在自己的 open 拦截里，用 open() 会递归到自己，
     * 栈直接冲爆（第一版就是这么段错误的）。 */
    g_fake_fd = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDWR | O_CLOEXEC, 0);
    return g_fake_fd;
}

static int is_binder(const char *p)
{
    return p && (strstr(p, "/dev/binder") || strstr(p, "/dev/hwbinder") ||
                 strstr(p, "/dev/vndbinder"));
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
static int write_incoming(uint8_t *r, int32_t rcap, struct incoming *in)
{
    if (rcap < 4 + (int32_t)sizeof(btxn)) { free(in->data); free(in); return 0; }
    uint32_t cmd = BR_TRANSACTION;
    memcpy(r, &cmd, 4);
    btxn t;
    memset(&t, 0, sizeof t);
    t.code = in->code;
    t.flags = in->flags;
    t.sender_pid = 0;
    t.sender_euid = 0;
    t.data_size = in->dlen;
    t.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)in->data;   /* BC_FREE_BUFFER 释放 */
    t.data.ptr.offsets.ptr = 0;
    t.offsets_size = 0;
    memcpy(r + 4, &t, sizeof t);
    t_cur_seq = in->seq;
    free(in);
    return 4 + (int32_t)sizeof(btxn);
}

/* 取一条事务给当前 looper 线程；没有就带超时等待。返回 1 表示拿到了。 */
static int take_incoming(struct incoming **out, long wait_ms)
{
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_nsec += (wait_ms % 1000) * 1000000L;
    ts.tv_sec += wait_ms / 1000 + ts.tv_nsec / 1000000000L;
    ts.tv_nsec %= 1000000000L;

    pthread_mutex_lock(&g_lock);
    while (!g_inq_head) {
        if (!g_conn_ok) { pthread_mutex_unlock(&g_lock); return 0; }
        if (pthread_cond_timedwait(&g_cv, &g_lock, &ts) == ETIMEDOUT) break;
    }
    struct incoming *in = g_inq_head;
    if (in) {
        g_inq_head = in->next;
        if (!g_inq_head) g_inq_tail = NULL;
    }
    pthread_mutex_unlock(&g_lock);
    *out = in;
    return in != NULL;
}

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

        if (low == BC_ENTER_LOOPER) {
            if (!t_is_looper) { t_is_looper = 1; g_looper_threads++; }
            continue;
        }
        if (low == BC_EXIT_LOOPER) {
            if (t_is_looper) { t_is_looper = 0; g_looper_threads--; }
            continue;
        }
        if (low == BC_ACQUIRE || low == BC_RELEASE || low == BC_INCREFS || low == BC_DECREFS) {
            off += 4;
            continue;
        }
        if (low == BC_REQUEST_DEATH_NOTIFICATION || low == BC_CLEAR_DEATH_NOTIFICATION) {
            off += 12;   /* handle + cookie */
            continue;
        }
        if (low == BC_FREE_BUFFER) {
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
                uint32_t handle = t.target.handle;

                if (handle == 0) {
                    uint8_t *out = NULL;
                    uint32_t outsz = 0;
                    uint32_t st = sm_dispatch(t.code, in, insz, &out, &outsz);
                    if (rused + 4 <= rcap) {
                        uint32_t c = BR_TRANSACTION_COMPLETE;
                        memcpy(r + rused, &c, 4); rused += 4;
                    }
                    if (st == 0 && out && rused + 4 + (int32_t)sizeof(btxn) <= rcap) {
                        uint32_t c = BR_REPLY;
                        memcpy(r + rused, &c, 4);
                        btxn rt;
                        memset(&rt, 0, sizeof rt);
                        rt.code = t.code;
                        rt.sender_pid = getpid();
                        rt.data_size = outsz;
                        rt.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)out;
                        memcpy(r + rused + 4, &rt, sizeof rt);
                        rused += 4 + (int32_t)sizeof(btxn);
                    } else if (out && rused + 4 + (int32_t)sizeof(btxn) > rcap) {
                        free(out);
                        if (rused + 4 <= rcap) {
                            uint32_t c = BR_FAILED_REPLY;
                            memcpy(r + rused, &c, 4); rused += 4;
                        }
                    } else if (st != 0 && rused + 4 <= rcap) {
                        uint32_t c = BR_FAILED_REPLY;
                        memcpy(r + rused, &c, 4); rused += 4;
                    }
                    continue;
                }

                uint8_t *out = NULL;
                uint32_t outsz = 0;
                uint32_t st = bus_transact(handle, t.code, t.flags, in, insz, &out, &outsz);
                if (rused + 4 <= rcap) {
                    uint32_t c = BR_TRANSACTION_COMPLETE;
                    memcpy(r + rused, &c, 4); rused += 4;
                }
                if ((t.flags & TF_ONE_WAY) == 0 && st == 0) {
                    if (rused + 4 + (int32_t)sizeof(btxn) <= rcap) {
                        uint32_t c = BR_REPLY;
                        memcpy(r + rused, &c, 4);
                        btxn rt;
                        memset(&rt, 0, sizeof rt);
                        rt.code = t.code;
                        rt.sender_pid = getpid();
                        rt.data_size = outsz;
                        rt.data.ptr.buffer.ptr = (uint64_t)(uintptr_t)out;
                        memcpy(r + rused + 4, &rt, sizeof rt);
                        rused += 4 + (int32_t)sizeof(btxn);
                    } else {
                        free(out);
                        if (rused + 4 <= rcap) {
                            uint32_t c = BR_FAILED_REPLY;
                            memcpy(r + rused, &c, 4); rused += 4;
                        }
                    }
                } else if ((t.flags & TF_ONE_WAY) == 0) {
                    free(out);
                    if (rused + 4 <= rcap) {
                        uint32_t c = BR_FAILED_REPLY;
                        memcpy(r + rused, &c, 4); rused += 4;
                    }
                } else {
                    free(out);   /* oneway：送出去就算完成 */
                }
                continue;
            }

            /* BC_REPLY：顺着事务号把应答送回发起方 */
            int s = ensure_conn();
            if (s >= 0 && t_cur_seq) {
                uint32_t dlen = (uint32_t)t.data_size;
                uint8_t *body = malloc(20 + dlen);
                if (body) {
                    memcpy(body, &t_cur_seq, 8);
                    memcpy(body + 8, &t.code, 4);
                    memcpy(body + 12, &t.flags, 4);
                    memcpy(body + 16, &dlen, 4);
                    if (dlen) memcpy(body + 20, (const void *)(uintptr_t)t.data.ptr.buffer.ptr, dlen);
                    send_frame(s, T_REPLY, body, 20 + dlen);
                    free(body);
                }
                t_cur_seq = 0;
            }
            if (rused + 4 <= rcap) {
                uint32_t c = BR_TRANSACTION_COMPLETE;
                memcpy(r + rused, &c, 4); rused += 4;
            }
            continue;
        }

        /* 未知写命令：吃掉一个 u32 参数以免解析跑飞 */
        off += 4;
        if (rused + 4 <= rcap) {
            uint32_t c = BR_NOOP;
            memcpy(r + rused, &c, 4); rused += 4;
        }
    }

    /* 读侧：looper 线程没别的事可做时就在这里等事务。
     * libbinder 的服务端循环是「写命令 + 读缓冲」，读缓冲空着就说明它想接活。 */
    if (rcap > 0 && rused == 0 && (t_is_looper || g_looper_threads > 0)) {
        struct incoming *in = NULL;
        if (take_incoming(&in, 800) && in) {
            rused += write_incoming(r + rused, rcap - rused, in);
        }
    }

    b->write_consumed = off;
    b->read_consumed = rused;
    return 0;
}

static int shim_ioctl(int fd, unsigned long req, void *arg)
{
    if (fd == g_fake_fd) {
        if (req == BINDER_VERSION) {
            if (arg) *(int32_t *)arg = 8;
            return 0;
        }
        if (req == BINDER_WRITE_READ && arg) return handle_write_read((bwtr *)arg);
        return 0;
    }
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