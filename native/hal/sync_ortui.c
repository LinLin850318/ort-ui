/* SPDX-License-Identifier: LGPL-3.0-or-later */
/*
 * sync_ortui.c —— 客机侧软件同步栅栏 libsync.so（对标 AndVM 的 a16_libsync）
 *
 * 真实 Android 里 SurfaceFlinger / libui 用 sync_file 栅栏（dma_fence）协调
 * 「GPU 还没画完 / 缓冲还在用」。容器里没有内核 dma_fence，这里用 eventfd 做
 * 进程内软件栅栏：
 *
 *   sw_sync_timeline_create()          建一条时间线（timeline 编号）
 *   sw_sync_fence_create(tl, name, seq) 在时间线上建一个序号为 seq 的栅栏，
 *                                       返回可 poll 的 fd（eventfd，可读=已触发）
 *   sw_sync_timeline_inc(tl, count)    推进时间线，触发所有 seq <= 当前位置的栅栏
 *   sw_sync_fence_destroy / sw_sync_timeline_destroy
 *   sync_wait(fd, timeout_ms)          等栅栏触发：0 成功，-ETIME 超时，-EINVAL 坏 fd
 *   sync_merge(name, fd1, fd2)         合并两个栅栏（两者都触发才算触发）
 *   sync_inc(fd)                       直接触发一个栅栏（等价于给它写 1）
 *
 * 局限（写清楚，不冒充内核实现）：栅栏与时间线的注册表在进程内，跨进程 fd
 * 传递后只能靠 eventfd 自身的「已写入」状态，不能把后来发生的 inc 传到别的进程。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/eventfd.h>
#include <unistd.h>

#define SYN_MAX_TL 32
#define SYN_MAX_FENCE 128
#define SYN_MAX_DEPS 4

typedef struct {
    int fd;
    int timeline;      /* -1 表示合并栅栏或游离栅栏 */
    uint32_t seq;
    int dep[SYN_MAX_DEPS]; /* 合并栅栏：依赖的其它栅栏槽位 */
    int ndep;
    int signaled;
    int alive;
} syn_fence_t;

typedef struct {
    int used;
    uint32_t pos;
} syn_tl_t;

static syn_tl_t g_tl[SYN_MAX_TL];
static syn_fence_t g_fence[SYN_MAX_FENCE];
static char g_names[SYN_MAX_FENCE][32];

static void mark_signaled(int slot)
{
    syn_fence_t *f = &g_fence[slot];
    if (!f->alive || f->signaled) return;
    f->signaled = 1;
    uint64_t one = 1;
    ssize_t w = write(f->fd, &one, sizeof one);
    (void)w;
}

static void try_merge_complete(int slot)
{
    syn_fence_t *f = &g_fence[slot];
    if (!f->alive || f->ndep == 0 || f->signaled) return;
    for (int i = 0; i < f->ndep; i++) {
        int d = f->dep[i];
        if (d < 0 || d >= SYN_MAX_FENCE || !g_fence[d].alive || !g_fence[d].signaled) return;
    }
    mark_signaled(slot);
}

static int find_fd(int fd)
{
    for (int i = 0; i < SYN_MAX_FENCE; i++)
        if (g_fence[i].alive && g_fence[i].fd == fd) return i;
    return -1;
}

int sw_sync_timeline_create(void)
{
    for (int i = 0; i < SYN_MAX_TL; i++) {
        if (!g_tl[i].used) {
            g_tl[i].used = 1; g_tl[i].pos = 0;
            return i + 1; /* timeline 句柄从 1 开始，0/-1 留给错误 */
        }
    }
    return -1;
}

static int tl_idx(int tl)
{
    int i = tl - 1;
    return (i >= 0 && i < SYN_MAX_TL && g_tl[i].used) ? i : -1;
}

int sw_sync_fence_create(int timeline, const char *name, unsigned seq)
{
    int ti = tl_idx(timeline);
    if (ti < 0) return -1;
    for (int i = 0; i < SYN_MAX_FENCE; i++) {
        if (g_fence[i].alive) continue;
        int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
        if (fd < 0) return -1;
        memset(&g_fence[i], 0, sizeof g_fence[i]);
        g_fence[i].fd = fd;
        g_fence[i].timeline = ti;
        g_fence[i].seq = seq;
        g_fence[i].alive = 1;
        snprintf(g_names[i], sizeof g_names[i], "%s", name ? name : "");
        if (seq <= g_tl[ti].pos) mark_signaled(i);
        return fd;
    }
    return -1;
}

int sw_sync_timeline_inc(int timeline, uint32_t count)
{
    int ti = tl_idx(timeline);
    if (ti < 0) return -1;
    g_tl[ti].pos += count;
    for (int i = 0; i < SYN_MAX_FENCE; i++) {
        syn_fence_t *f = &g_fence[i];
        if (f->alive && f->timeline == ti && !f->signaled && f->seq <= g_tl[ti].pos)
            mark_signaled(i);
    }
    for (int i = 0; i < SYN_MAX_FENCE; i++) try_merge_complete(i);
    return 0;
}

void sw_sync_fence_destroy(int fd)
{
    int i = find_fd(fd);
    if (i < 0) return;
    close(g_fence[i].fd);
    g_fence[i].alive = 0;
    g_fence[i].signaled = 0;
}

void sw_sync_timeline_destroy(int timeline)
{
    int ti = tl_idx(timeline);
    if (ti < 0) return;
    for (int i = 0; i < SYN_MAX_FENCE; i++)
        if (g_fence[i].alive && g_fence[i].timeline == ti) sw_sync_fence_destroy(g_fence[i].fd);
    g_tl[ti].used = 0;
}

int sync_wait(int fd, int timeout)
{
    if (fd < 0) return -EINVAL;
    struct pollfd p = { .fd = fd, .events = POLLIN };
    int rc = poll(&p, 1, timeout);
    if (rc < 0) return -errno;
    if (rc == 0) return -ETIME;
    if (p.revents & POLLIN) return 0;
    return -EINVAL;
}

int sync_inc(int fd)
{
    int i = find_fd(fd);
    if (i < 0) return -EINVAL;
    mark_signaled(i);
    for (int k = 0; k < SYN_MAX_FENCE; k++) try_merge_complete(k);
    return 0;
}

int sync_dec(int fd)
{
    (void)fd;
    return 0; /* 软件栅栏不计引用，留着符号不为别的 */
}

/* 合并两个栅栏：两者都触发后新栅栏才触发 */
int sync_merge(const char *name, int fd1, int fd2)
{
    int s1 = find_fd(fd1), s2 = find_fd(fd2);
    if (s1 < 0 || s2 < 0) return -EINVAL;
    for (int i = 0; i < SYN_MAX_FENCE; i++) {
        if (g_fence[i].alive) continue;
        int fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
        if (fd < 0) return -1;
        memset(&g_fence[i], 0, sizeof g_fence[i]);
        g_fence[i].fd = fd;
        g_fence[i].timeline = -1;
        g_fence[i].dep[0] = s1; g_fence[i].dep[1] = s2;
        g_fence[i].ndep = 2;
        g_fence[i].alive = 1;
        snprintf(g_names[i], sizeof g_names[i], "%s", name ? name : "");
        try_merge_complete(i);
        return fd;
    }
    return -1;
}

/* 新增：查栅栏名字（自检/调试用） */
const char *sync_get_name(int fd)
{
    int i = find_fd(fd);
    return i < 0 ? "" : g_names[i];
}