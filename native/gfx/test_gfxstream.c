/* SPDX-License-Identifier: GPL-3.0-or-later */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include "gfxstream_proto.h"
#include <unistd.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>

int gfxstream_replay(const uint8_t *, size_t, const char *);

static const char *VS =
"attribute vec2 aPos;\n"
"varying vec2 v_uv;\n"
"void main(){ v_uv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }\n";

/* 带分支 + 循环 + 纹理 + 渐变，验证 gfxstream 回放会把复杂 GLSL 也跑起来 */
static const char *FS =
"precision mediump float;\n"
"varying vec2 v_uv;\n"
"uniform sampler2D uTex;\n"
"uniform vec4 uColor;\n"
"void main(){\n"
"  vec4 t = texture2D(uTex, v_uv);\n"
"  float acc = 0.0;\n"
"  for (int i = 0; i < 6; i++) { acc += 0.12 * float(i); }\n"
"  if (v_uv.x > 0.5) { gl_FragColor = mix(t, uColor, acc); }\n"
"  else { gl_FragColor = vec4(v_uv.x, acc, 0.6, 1.0); }\n"
"}\n";

int main(int argc, char **argv)
{
    static uint8_t buf[1 << 20];
    size_t off = asg_begin(buf, sizeof buf);

    int32_t win[2] = {320, 240};
    off = asg_put(buf, sizeof buf, off, OP_SET_WINDOW_SIZE, win, sizeof win);
    int32_t ver = 2;
    off = asg_put(buf, sizeof buf, off, OP_CREATE_CONTEXT, &ver, 4);
    off = asg_put(buf, sizeof buf, off, OP_CREATE_SURFACE, win, sizeof win);
    off = asg_put(buf, sizeof buf, off, OP_MAKE_CURRENT, NULL, 0);

    /* 64x64 棋盘纹理 */
    static uint8_t tex[64 * 64 * 4];
    for (int y = 0; y < 64; y++)
        for (int x = 0; x < 64; x++) {
            uint8_t *q = tex + ((size_t)y * 64 + x) * 4;
            int c = ((x / 8) + (y / 8)) & 1;
            q[0] = c ? 230 : 40; q[1] = c ? 90 : 180; q[2] = c ? 40 : 210; q[3] = 255;
        }
    uint8_t tpay[12 + sizeof tex];
    int32_t th[3] = {7, 64, 64};
    memcpy(tpay, th, 12);
    memcpy(tpay + 12, tex, sizeof tex);
    off = asg_put(buf, sizeof buf, off, OP_UPLOAD_TEXTURE, tpay, sizeof tpay);

    /* 着色器 */
    size_t vsl = strlen(VS), fsl = strlen(FS);
    uint8_t spay[4096];
    size_t so = 0;
    int32_t v32 = (int32_t)vsl; memcpy(spay + so, &v32, 4); so += 4;
    memcpy(spay + so, VS, vsl); so += vsl;
    int32_t f32n = (int32_t)fsl; memcpy(spay + so, &f32n, 4); so += 4;
    memcpy(spay + so, FS, fsl); so += fsl;
    off = asg_put(buf, sizeof buf, off, OP_SET_SHADERS, spay, (uint32_t)so);

    struct { float x0, y0, x1, y1; uint32_t color, tex; } dq = {0, 0, 320, 240, 0xFF3FA9F5u, 7};
    off = asg_put(buf, sizeof buf, off, OP_DRAW_QUAD, &dq, sizeof dq);
    off = asg_put(buf, sizeof buf, off, OP_SWAP, NULL, 0);
    off = asg_put(buf, sizeof buf, off, OP_FINISH, NULL, 0);

    printf("[test] stream %zu bytes\n", off);
    /* --sock <path>：不本地回放，把命令流发给宿主 gfxstreamd（跨进程路径） */
    if (argc >= 3 && !strcmp(argv[1], "--sock")) {
        int fd = socket(AF_UNIX, SOCK_STREAM, 0);
        if (fd < 0) { perror("socket"); return 1; }
        struct sockaddr_un a;
        memset(&a, 0, sizeof a);
        a.sun_family = AF_UNIX;
        snprintf(a.sun_path, sizeof a.sun_path, "%s", argv[2]);
        if (connect(fd, (struct sockaddr *)&a, sizeof a) != 0) {
            fprintf(stderr, "[test] 连不上 %s: %s\n", argv[2], strerror(errno));
            close(fd);
            return 1;
        }
        uint32_t len = (uint32_t)off;
        if (write(fd, &len, 4) != 4 ||
            write(fd, buf, off) != (ssize_t)off) {
            fprintf(stderr, "[test] 发送失败\n");
            close(fd);
            return 1;
        }
        int32_t rep[3] = { -99, 0, 0 };
        if (read(fd, rep, sizeof rep) != (ssize_t)sizeof rep) {
            fprintf(stderr, "[test] 没收到宿主应答\n");
            close(fd);
            return 1;
        }
        close(fd);
        printf("[test] 宿主回放 rc=%d frames=%d draws=%d\n", rep[0], rep[1], rep[2]);
        return rep[0];
    }
    int rc = gfxstream_replay(buf, off, argv[1] ? argv[1] : "gfxstream_out.ppm");
    printf("[test] replay rc=%d (0=ok)\n", rc);
    return rc;
}
