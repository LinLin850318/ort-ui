/* SPDX-License-Identifier: GPL-3.0-or-later */
/* GLSL VM 的最小验证：直接给出片元着色器，打印几个像素的求值结果 */
#include <stdio.h>
#include <stdint.h>
typedef struct GvProg GvProg;
GvProg *gv_compile(const char *fs);
int gv_ok(GvProg *p);
uint32_t gv_eval_pixel(GvProg *p, float u, float v, int tex_slot);
void gv_free(GvProg *p);

static void run_case(const char *name, const char *fs)
{
    GvProg *p = gv_compile(fs);
    if (!gv_ok(p)) { printf("%-22s COMPILE FAIL\n", name); return; }
    uint32_t c = gv_eval_pixel(p, 0.25f, 0.5f, 0);
    printf("%-22s rgba=(%3u,%3u,%3u,%3u)\n", name,
           c & 0xFF, (c >> 8) & 0xFF, (c >> 16) & 0xFF, (c >> 24) & 0xFF);
    gv_free(p);
}

int main(void)
{
    run_case("const", "void main(){ gl_FragColor = vec4(0.5, 0.25, 0.75, 1.0); }");
    run_case("plus-eq", "void main(){ float a = 0.0; a += 0.25; a += 0.25; gl_FragColor = vec4(a,0.0,0.0,1.0); }");
    run_case("for-unroll", "void main(){ float a = 0.0; for (int i = 0; i < 4; i++) { a += 0.2; } gl_FragColor = vec4(a,0.0,0.0,1.0); }");
    run_case("for-floati", "void main(){ float a = 0.0; for (int i = 0; i < 4; i++) { a += 0.1 * float(i); } gl_FragColor = vec4(a,0.0,0.0,1.0); }");
    run_case("if-branch", "void main(){ float a = 0.0; if (0.2 < 0.5) { a = 0.8; } else { a = 0.1; } gl_FragColor = vec4(a,0.0,0.0,1.0); }");
    run_case("nested-loop-if", "void main(){ float a = 0.0; for (int i = 0; i < 3; i++) { for (int j = 0; j < 2; j++) { if (i > 0) { a += 0.1; } else { a += 0.05; } } } gl_FragColor = vec4(a,0.0,0.0,1.0); }");
    return 0;
}
