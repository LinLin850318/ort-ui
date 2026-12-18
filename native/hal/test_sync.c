/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * libsync 自检：时间线 + 栅栏等待 + 合并
 *   tl = sw_sync_timeline_create()
 *   f1 = sw_sync_fence_create(tl, "frame1", 1) → sync_wait(f1, 20ms) 应超时
 *   sw_sync_timeline_inc(tl, 1) → sync_wait(f1, 0) 应成功
 *   f2 = fence(seq=2)，fm = sync_merge("dup", f1, f2)：f1 已触发、f2 未触发 → 超时
 *   sw_sync_timeline_inc(tl, 1) → fm 触发，sync_wait(fm, 0) 成功
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <errno.h>

int sw_sync_timeline_create(void);
int sw_sync_fence_create(int timeline, const char *name, unsigned seq);
int sw_sync_timeline_inc(int timeline, unsigned count);
void sw_sync_fence_destroy(int fd);
void sw_sync_timeline_destroy(int timeline);
int sync_wait(int fd, int timeout);
int sync_merge(const char *name, int fd1, int fd2);
int sync_dec(int fd);
const char *sync_get_name(int fd);

int main(void)
{
    int ok = 1;
    int tl = sw_sync_timeline_create();
    printf("[sync] timeline=%d\n", tl);
    int f1 = sw_sync_fence_create(tl, "frame1", 1);
    int f2 = sw_sync_fence_create(tl, "frame2", 2);
    printf("[sync] f1=%d(%s) f2=%d(%s)\n", f1, sync_get_name(f1), f2, sync_get_name(f2));
    if (f1 < 0 || f2 < 0) return 1;

    int r = sync_wait(f1, 20);
    printf("[sync] wait f1 before inc -> %d (expect -ETIME=%d)\n", r, -ETIME);
    if (r != -ETIME) ok = 0;

    sw_sync_timeline_inc(tl, 1);
    r = sync_wait(f1, 0);
    printf("[sync] wait f1 after inc(1) -> %d\n", r);
    if (r != 0) ok = 0;
    r = sync_wait(f2, 0);
    printf("[sync] wait f2 after inc(1) -> %d (still pending)\n", r);
    if (r != -ETIME) ok = 0;

    int fm = sync_merge("dup", f1, f2);
    printf("[sync] merge -> fd=%d name=%s\n", fm, fm >= 0 ? sync_get_name(fm) : "?");
    if (fm < 0) { ok = 0; }
    else {
        r = sync_wait(fm, 10);
        printf("[sync] wait merged before inc(2) -> %d (expect -ETIME)\n", r);
        if (r != -ETIME) ok = 0;
        sw_sync_timeline_inc(tl, 1);
        r = sync_wait(fm, 0);
        printf("[sync] wait merged after inc(2) -> %d\n", r);
        if (r != 0) ok = 0;
        sw_sync_fence_destroy(fm);
    }
    (void)sync_dec(f1);
    sw_sync_timeline_destroy(tl);
    printf("[sync] %s\n", ok ? "PASS" : "FAIL");
    return ok ? 0 : 1;
}
