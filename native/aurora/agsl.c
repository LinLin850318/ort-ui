/* agsl —— 把 GLSL 子集和 TGSI 文本编译成 Aurora 着色器 ISA。
 *
 * 支持的 GLSL 子集（固定绑定，够把内置着色器原样搬过来）：
 *   uniform vec3 uLight; uniform float uAmbient; uniform mat4 uMvp;
 *   in vec3 aPos; in vec3 aNrm; in vec2 aUv; in vec4 aCol;
 *   out vec2 vUv; out vec3 vNrm; out vec4 vCol;
 *   vec3/vec4 构造（vec4(vec3, w) 形态）、.x/.y/.z/.w/.rgb/.xyz、
 *   + - * 、dot/normalize/max/min/mix(常量 t)/texture2D/pow、Mat4 * Vec4。
 * 不支持：任意四参 vec4 构造、分支、循环、自定义函数、矩阵乘法以外的数组寻址。
 */
#include <ctype.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "a3d.h"
#include "agsl.h"

typedef struct {
    char name[24];
    int reg;
} agsym;

typedef struct {
    const char *p;
    aprog *out;
    int frag;
    agsym sym[32];
    int nsym;
    int used[16];
    int mark[16];
    int failed;
} agctx;

static void fail(agctx *g, const char *msg)
{
    if (!g->failed) {
        snprintf(g->out->error, sizeof(g->out->error), "%s", msg);
        g->out->ok = 0;
        g->failed = 1;
    }
}

static void skip(agctx *g)
{
    while (*g->p) {
        if (isspace((unsigned char)*g->p)) { g->p++; continue; }
        if (g->p[0] == '/' && g->p[1] == '/') {
            while (*g->p && *g->p != '\n') g->p++;
            continue;
        }
        if (g->p[0] == '/' && g->p[1] == '*') {
            g->p += 2;
            while (*g->p && !(g->p[0] == '*' && g->p[1] == '/')) g->p++;
            if (*g->p) g->p += 2;
            continue;
        }
        if (*g->p == '#') {
            while (*g->p && *g->p != '\n') g->p++;
            continue;
        }
        break;
    }
}

static int ident(agctx *g, char *buf, int cap)
{
    skip(g);
    int n = 0;
    if (!(isalpha((unsigned char)*g->p) || *g->p == '_')) return 0;
    while (isalnum((unsigned char)*g->p) || *g->p == '_') {
        if (n + 1 < cap) buf[n++] = *g->p;
        g->p++;
    }
    buf[n] = 0;
    return 1;
}

static int punct(agctx *g, char c)
{
    skip(g);
    if (*g->p == c) { g->p++; return 1; }
    return 0;
}

static int num(agctx *g, float *out)
{
    skip(g);
    if (!(isdigit((unsigned char)*g->p) || *g->p == '.')) return 0;
    char *end = NULL;
    *out = strtof(g->p, &end);
    if (end == g->p) return 0;
    g->p = end;
    if (*g->p == 'f' || *g->p == 'F') g->p++;
    return 1;
}

static int lookup(agctx *g, const char *name)
{
    for (int i = 0; i < g->nsym; i++)
        if (!strcmp(g->sym[i].name, name)) return g->sym[i].reg;
    return -1;
}

static void bind(agctx *g, const char *name, int reg)
{
    if (g->nsym >= 32) return;
    snprintf(g->sym[g->nsym].name, sizeof(g->sym[0].name), "%s", name);
    g->sym[g->nsym].reg = reg;
    g->nsym++;
    if (reg >= 0 && reg < 16) g->used[reg] = 2;   /* 2 = 长期占用 */
}

static int alloc_reg(agctx *g)
{
    int lo = g->frag ? 4 : 5;
    int hi = 15;
    for (int r = lo; r <= hi; r++)
        if (!g->used[r]) { g->used[r] = 1; return r; }
    fail(g, "寄存器不够（表达式太深）");
    return 0;
}

/* 表达式算完就把操作数临时寄存器还回去，避免深度一上来就爆寄存器。 */
static void maybe_free(agctx *g, int reg)
{
    if (reg > 0 && reg < 16 && g->used[reg] == 1) g->used[reg] = 0;
}

static void mark_temps(agctx *g)
{
    for (int i = 0; i < 16; i++) g->mark[i] = g->used[i];
}

static void release_temps(agctx *g)
{
    for (int i = 0; i < 16; i++)
        if (g->used[i] == 1) g->used[i] = 0;
    (void)g->mark;
}

static int emit_imm(agctx *g, float x, float y, float z, float w)
{
    int d = alloc_reg(g);
    if (!d) return 0;
    a3d_prog_imm(g->out, AOP_IMM, d, 0, x, y, z, w);
    return d;
}

static int compile_expr(agctx *g);

static int compile_args(agctx *g, int *regs, const char **names, int max)
{
    int n = 0;
    if (punct(g, ')')) return 0;
    do {
        if (n < max) {
            agsym save[32];
            memcpy(save, g->sym, sizeof(save));
            int ns = g->nsym;
            regs[n] = compile_expr(g);
            /* 参数里的临时符号不泄漏到外层 */
            g->nsym = ns;
            memcpy(g->sym, save, sizeof(save));
            (void)names;
            n++;
        } else {
            compile_expr(g);
        }
        skip(g);
    } while (punct(g, ','));
    punct(g, ')');
    return n;
}

static int compile_call(agctx *g, const char *name)
{
    int a[4] = {0, 0, 0, 0};
    int n = compile_args(g, a, NULL, 4);

    if (!strcmp(name, "vec4")) {
        if (n >= 2) {
            int d = alloc_reg(g);
            if (!d) return 0;
            a3d_prog_push(g->out, AOP_BCW, d, a[0], a[1], 0);
            return d;
        }
        if (n == 1) return a[0];
        fail(g, "vec4() 只支持 vec4(vec3, w) 或单参");
        return 0;
    }
    if (!strcmp(name, "vec3") || !strcmp(name, "vec2")) {
        if (n >= 1) return a[0];
        fail(g, "vec3()/vec2() 需要参数");
        return 0;
    }
    if (!strcmp(name, "dot")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_DP3, d, a[0], a[1], 0);
        maybe_free(g, a[0]);
        maybe_free(g, a[1]);
        return d;
    }
    if (!strcmp(name, "normalize")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_NRM, d, a[0], 0, 0);
        maybe_free(g, a[0]);
        return d;
    }
    if (!strcmp(name, "max") || !strcmp(name, "min")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, !strcmp(name, "max") ? AOP_MAX : AOP_MIN, d, a[0], a[1], 0);
        return d;
    }
    if (!strcmp(name, "texture2D") || !strcmp(name, "texture")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_SAMPLE, d, a[n >= 2 ? 1 : 0], 0, 0);
        return d;
    }
    if (!strcmp(name, "pow")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_POW, d, a[0], 0, 0);
        return d;
    }
    if (!strcmp(name, "mix")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_LERP, d, a[0], a[1], 0);
        return d;
    }
    if (!strcmp(name, "length")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_DP3, d, a[0], a[0], 0);
        return d;
    }
    char msg[64];
    snprintf(msg, sizeof(msg), "不支持的函数 %s", name);
    fail(g, msg);
    return 0;
}

/* 标识符后的 .xyz 取分量 */
static int compile_swizzle(agctx *g, int src)
{
    skip(g);
    if (*g->p != '.') return src;
    g->p++;
    char c = *g->p;
    if (c == 'x' || c == 'y' || c == 'z' || c == 'w') {
        g->p++;
        int idx = c == 'x' ? 0 : c == 'y' ? 1 : c == 'z' ? 2 : 3;
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_imm(g->out, AOP_SWZ, d, src, (float)idx, (float)idx, (float)idx, (float)idx);
        return d;
    }
    if (c == 'r' || c == 'g' || c == 'b' || c == 'a') {
        g->p++;
        int idx = c == 'r' ? 0 : c == 'g' ? 1 : c == 'b' ? 2 : 3;
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_imm(g->out, AOP_SWZ, d, src, (float)idx, (float)idx, (float)idx, (float)idx);
        return d;
    }
    /* .xyz / .rgb / .xy：整体当 vec4 用，w 分量按需忽略 */
    const char *p = g->p;
    int len = 0;
    while (p[len] && (p[len] == 'x' || p[len] == 'y' || p[len] == 'z' ||
                      p[len] == 'r' || p[len] == 'g' || p[len] == 'b' || p[len] == 'w')) len++;
    if (len == 3 || len == 2) {
        g->p += len;
        return src;
    }
    fail(g, "不支持的 swizzle");
    return 0;
}

static int compile_primary(agctx *g)
{
    skip(g);
    if (punct(g, '(')) {
        int r = compile_expr(g);
        punct(g, ')');
        return r;
    }
    if (punct(g, '-')) {
        int r = compile_primary(g);
        int z = emit_imm(g, 0, 0, 0, 0);
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_SUB, d, z, r, 0);
        return d;
    }
    float v;
    if (num(g, &v)) return emit_imm(g, v, v, v, v);

    char name[24];
    if (!ident(g, name, sizeof(name))) {
        fail(g, "表达式里出现无法识别的符号");
        return 0;
    }
    skip(g);
    if (*g->p == '(') {
        g->p++;
        return compile_call(g, name);
    }
    int reg = lookup(g, name);
    if (reg < 0) {
        char msg[64];
        snprintf(msg, sizeof(msg), "未声明的名字 %s", name);
        fail(g, msg);
        return 0;
    }
    return compile_swizzle(g, reg);
}

static int compile_mul(agctx *g)
{
    int l = compile_primary(g);
    skip(g);
    while (*g->p == '*') {
        g->p++;
        int r = compile_primary(g);
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_MUL, d, l, r, 0);
        maybe_free(g, l);
        maybe_free(g, r);
        l = d;
        skip(g);
    }
    return l;
}

static int compile_expr(agctx *g)
{
    int l = compile_mul(g);
    skip(g);
    while (*g->p == '+' || *g->p == '-') {
        char op = *g->p++;
        int r = compile_mul(g);
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, op == '+' ? AOP_ADD : AOP_SUB, d, l, r, 0);
        maybe_free(g, l);
        maybe_free(g, r);
        l = d;
        skip(g);
    }
    return l;
}

/* 把 gl_Position / vUv 之类的左值映射到固定寄存器 */
static int lvalue(agctx *g, const char *name)
{
    if (!strcmp(name, "gl_Position")) return 0;
    if (!strcmp(name, "gl_FragColor")) return 15;
    int r = lookup(g, name);
    return r;
}

static void parse_decl(agctx *g, const char *kind, int stage_vertex)
{
    /* uniform / in / attribute / out / varying / precision 都只是登记，不产生指令 */
    if (!strcmp(kind, "precision")) {
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        return;
    }
    (void)stage_vertex;
    char type[16], name[24];
    if (!ident(g, type, sizeof(type))) return;
    if (!ident(g, name, sizeof(name))) return;
    int reg = -1;
    if (!strcmp(name, "uLight")) reg = 13;
    else if (!strcmp(name, "uAmbient")) reg = 14;
    else if (!strcmp(name, "uMvp")) reg = -2;      /* 矩阵：交给 AOP_MAT4 */
    else if (!strcmp(name, "aPos")) reg = 1;
    else if (!strcmp(name, "aNrm")) reg = 2;
    else if (!strcmp(name, "aUv")) reg = 3;
    else if (!strcmp(name, "aCol")) reg = 4;
    else if (!strcmp(name, "vUv")) reg = 8;
    else if (!strcmp(name, "vNrm")) reg = 9;
    else if (!strcmp(name, "vCol")) reg = 10;
    else if (!strcmp(name, "vView")) reg = 2;
    else if (!strcmp(name, "oColor")) reg = 15;
    if (g->frag) {
        /* 片元的输入来自顶点插值，位置与顶点阶段不同 */
        if (!strcmp(name, "vUv")) reg = 0;
        else if (!strcmp(name, "vNrm")) reg = 1;
        else if (!strcmp(name, "vCol")) reg = 3;
    }
    if (reg != -1) bind(g, name, reg);
    else bind(g, name, alloc_reg(g));
    while (*g->p && *g->p != ';') g->p++;
    punct(g, ';');
}

int agsl_compile(const char *src, int fragment, aprog *out)
{
    agctx g;
    memset(&g, 0, sizeof(g));
    memset(out, 0, sizeof(*out));
    out->ok = 1;
    out->name = fragment ? "agsl.fs" : "agsl.vs";
    g.p = src;
    g.out = out;
    g.frag = fragment;

    for (;;) {
        skip(&g);
        if (!*g.p) break;
        char tok[24];
        const char *save = g.p;
        if (!ident(&g, tok, sizeof(tok))) { g.p = save + 1; continue; }
        if (!strcmp(tok, "void")) {
            char fn[24];
            if (!ident(&g, fn, sizeof(fn))) continue;
            if (punct(&g, '(')) {
                while (*g.p && *g.p != ')') g.p++;
                punct(&g, ')');
            }
            if (!punct(&g, '{')) continue;
            /* 函数体 */
            for (;;) {
                skip(&g);
                if (*g.p == '}') { g.p++; break; }
                if (!*g.p) break;
                char t[24];
                mark_temps(&g);
                if (!ident(&g, t, sizeof(t))) { g.p++; continue; }
                if (!strcmp(t, "return")) {
                    while (*g.p && *g.p != ';') g.p++;
                    punct(&g, ';');
                    continue;
                }
                if (!strcmp(t, "float") || !strcmp(t, "vec2") || !strcmp(t, "vec3") ||
                    !strcmp(t, "vec4") || !strcmp(t, "mat4")) {
                    char nm[24];
                    if (!ident(&g, nm, sizeof(nm))) continue;
                    bind(&g, nm, alloc_reg(&g));
                    if (punct(&g, '=')) {
                        int r = compile_expr(&g);
                        int d = lookup(&g, nm);
                        a3d_prog_push(out, AOP_MOV, d, r, 0, 0);
                    }
                    punct(&g, ';');
                    release_temps(&g);
                    continue;
                }
                /* 赋值：lvalue = expr ; */
                int dst = lvalue(&g, t);
                int ismat = 0;
                if (dst == -1) {
                    char msg[64];
                    snprintf(msg, sizeof(msg), "未知左值 %s", t);
                    fail(&g, msg);
                    while (*g.p && *g.p != ';') g.p++;
                    punct(&g, ';');
                    continue;
                }
                if (!punct(&g, '=')) { while (*g.p && *g.p != ';') g.p++; punct(&g, ';'); continue; }
                /* Mat4 * vec4(...) 模式：直接 AOP_MAT4 */
                const char *save2 = g.p;
                char maybe[24];
                if (ident(&g, maybe, sizeof(maybe)) && !strcmp(maybe, "uMvp")) {
                    if (punct(&g, '*')) {
                        int v = compile_primary(&g);
                        int r = alloc_reg(&g);
                        if (!r) continue;
                        a3d_prog_push(out, AOP_MAT4, r, v, 0, 0);
                        a3d_prog_push(out, AOP_MOV, dst, r, 0, 0);
                        while (*g.p && *g.p != ';') g.p++;
                        punct(&g, ';');
                        release_temps(&g);
                        ismat = 1;
                        (void)ismat;
                        continue;
                    }
                }
                g.p = save2;
                int r = compile_expr(&g);
                if (!g.failed) a3d_prog_push(out, AOP_MOV, dst, r, 0, 0);
                while (*g.p && *g.p != ';') g.p++;
                punct(&g, ';');
                release_temps(&g);
            }
            continue;
        }
        if (!strcmp(tok, "uniform") || !strcmp(tok, "in") || !strcmp(tok, "out") ||
            !strcmp(tok, "attribute") || !strcmp(tok, "varying") ||
            !strcmp(tok, "precision") || !strcmp(tok, "const")) {
            parse_decl(&g, tok, !fragment);
            continue;
        }
        /* 其它顶层内容跳过 */
        while (*g.p && *g.p != ';' && *g.p != '}') g.p++;
        if (*g.p == ';') g.p++;
    }
    a3d_prog_push(out, AOP_END, 0, 0, 0, 0);
    if (g.failed) return -1;
    out->ok = 1;
    return 0;
}

/* ---------------- TGSI ---------------- */

static int tgsi_reg(agctx *g, const char *tok)
{
    /* IN[n] / OUT[n] / TEMP[n] */
    const char *br = strchr(tok, '[');
    if (!br) return -1;
    int n = atoi(br + 1);
    if (!strncmp(tok, "IN", 2)) return n;
    if (!strncmp(tok, "TEMP", 4)) return (g->frag ? 4 : 5) + n;
    if (!strncmp(tok, "OUT", 3)) {
        if (g->frag) return 15;
        return n == 0 ? 0 : 7 + n;
    }
    return -1;
}

int agsl_compile_tgsi(const char *src, int fragment, aprog *out)
{
    agctx g;
    memset(&g, 0, sizeof(g));
    memset(out, 0, sizeof(*out));
    out->ok = 1;
    out->name = fragment ? "tgsi.fs" : "tgsi.vs";
    g.out = out;
    g.frag = fragment;

    char buf[8192];
    snprintf(buf, sizeof(buf), "%s", src);
    char *line = strtok(buf, ";\n");
    while (line) {
        char op[24] = {0}, a1[32] = {0}, a2[32] = {0}, a3[32] = {0};
        int n = sscanf(line, " %23s %31s %31s %31s", op, a1, a2, a3);
        if (n >= 1) {
            int dst = 0, s0 = 0, s1 = 0;
            if (!strcmp(op, "DCL") || !strcmp(op, "PROPERTY") || !strcmp(op, "IMM") ||
                !strcmp(op, "END") || !strcmp(op, "DECL")) {
                /* 声明与结束标记不产生指令 */
            } else if (!strcmp(op, "MOV") || !strcmp(op, "MUL") || !strcmp(op, "ADD") ||
                       !strcmp(op, "SUB") || !strcmp(op, "DP3") || !strcmp(op, "DP4") ||
                       !strcmp(op, "NRM") || !strcmp(op, "MAX") || !strcmp(op, "MIN") ||
                       !strcmp(op, "TEX")) {
                if (n >= 2) {
                    char *comma = strchr(a1, ',');
                    if (comma) *comma = 0;
                    dst = tgsi_reg(&g, a1);
                    char *p = comma ? comma + 1 : NULL;
                    char *sp = p;
                    if (!sp) sp = strchr(line, ',');
                    if (sp) {
                        s0 = tgsi_reg(&g, sp + 1);
                        char *c2 = strchr(sp + 1, ',');
                        if (c2) s1 = tgsi_reg(&g, c2 + 1);
                    }
                    if (dst < 0) dst = 15;
                    int opc = AOP_MOV;
                    if (!strcmp(op, "MUL")) opc = AOP_MUL;
                    else if (!strcmp(op, "ADD")) opc = AOP_ADD;
                    else if (!strcmp(op, "SUB")) opc = AOP_SUB;
                    else if (!strcmp(op, "DP3")) opc = AOP_DP3;
                    else if (!strcmp(op, "DP4")) opc = AOP_DP4;
                    else if (!strcmp(op, "NRM")) opc = AOP_NRM;
                    else if (!strcmp(op, "MAX")) opc = AOP_MAX;
                    else if (!strcmp(op, "MIN")) opc = AOP_MIN;
                    else if (!strcmp(op, "TEX")) opc = AOP_SAMPLE;
                    if (s0 < 0) s0 = 0;
                    if (s1 < 0) s1 = 0;
                    a3d_prog_push(out, opc, dst, s0, s1, 0);
                }
            }
        }
        line = strtok(NULL, ";\n");
    }
    a3d_prog_push(out, AOP_END, 0, 0, 0, 0);
    return 0;
}