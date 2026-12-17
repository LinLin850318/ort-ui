/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * sf_proxy —— SurfaceFlinger 事务代理。
 *
 * guest 侧的合成结果本来走 SurfaceFlinger 的 binder 事务交给 gfxstream。
 * 这里把它接成一条简单通路：socket 收到一帧 QUEUE_BUFFER 就写进盒子的
 * fb0（fbtool 建的格式），宿主 fbtool dump 就能看到 guest 画的画面。
 *
 * 帧格式: uint32 code | uint32 w | uint32 h | payload(RGB565, w*h*2)
 * code: 4 = QUEUE_BUFFER，1 = SET_TRANSACTION_STATE（忽略但回应）
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>

#define FB_MAGIC "ANDFB01\n"
struct fb_header { char magic[8]; uint32_t w, h, bpp, stride; };

static int read_full(int fd, void *b, size_t n)
{ size_t o=0; while(o<n){ ssize_t r=read(fd,(char*)b+o,n-o); if(r<=0) return -1; o+=(size_t)r;} return 0; }

static int write_full(int fd, const void *b, size_t n)
{ size_t o=0; while(o<n){ ssize_t w=write(fd,(const char*)b+o,n-o); if(w<=0) return -1; o+=(size_t)w;} return 0; }

static int fb_open(const char *root, struct fb_header *hd)
{
    char path[4096];
    snprintf(path, sizeof path, "%s/dev/graphics/fb0", root);
    FILE *f = fopen(path, "r+b");
    if (!f) { perror(path); return -1; }
    if (fread(hd, sizeof *hd, 1, f) != 1 || memcmp(hd->magic, FB_MAGIC, 8) != 0) {
        fprintf(stderr, "fb0 格式不对\n"); fclose(f); return -1;
    }
    rewind(f);
    fseek(f, 0, SEEK_SET);
    return fileno(f);
}

int main(int argc, char **argv)
{
    if (argc < 4 || strcmp(argv[1], "serve") != 0) {
        fprintf(stderr, "用法: %s serve <sock> <盒子根>\n", argv[0]); return 2;
    }
    const char *sock = argv[2], *root = argv[3];
    struct fb_header hd;
    int fbfd = fb_open(root, &hd);
    if (fbfd < 0) return 1;

    int srv = socket(AF_UNIX, SOCK_STREAM, 0);
    if (srv < 0) { perror("socket"); return 1; }
    struct sockaddr_un a; memset(&a,0,sizeof a); a.sun_family=AF_UNIX;
    snprintf(a.sun_path, sizeof a.sun_path, "%s", sock);
    unlink(sock);
    if (bind(srv,(struct sockaddr*)&a,sizeof a)!=0){perror("bind");return 1;}
    if (listen(srv,4)!=0){perror("listen");return 1;}
    printf("SF 代理就绪：%s -> %s/dev/graphics/fb0 (%ux%u)\n", sock, root, hd.w, hd.h);
    fflush(stdout);

    for (;;) {
        int c = accept(srv,NULL,NULL);
        if (c < 0) { if (errno==EINTR) continue; break; }
        for (;;) {
            uint32_t hdr[3];
            if (read_full(c,hdr,sizeof hdr)!=0) break;
            uint32_t code=hdr[0], w=hdr[1], h=hdr[2];
            size_t bytes=(size_t)w*h*2;
            if (bytes > 64u*1024*1024) break;
            uint8_t *px = malloc(bytes?bytes:1);
            if (!px) break;
            if (bytes && read_full(c,px,bytes)!=0) { free(px); break; }
            int applied = 0;
            if (code == 4 && w == hd.w && h == hd.h && bytes) {
                /* 整帧覆盖：写到头部之后 */
                off_t off = (off_t)sizeof(struct fb_header);
                if (pwrite(fbfd, px, bytes, off) == (ssize_t)bytes) applied = 1;
            }
            free(px);
            uint32_t ack[2] = { code, applied ? 0u : 1u };
            if (write_full(c, ack, sizeof ack) != 0) break;
        }
        close(c);
    }
    return 0;
}
