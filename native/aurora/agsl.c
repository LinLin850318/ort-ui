/* SPDX-License-Identifier: GPL-3.0-or-later */
/* agsl —— GLSL 子集 / TGSI 文本 → Aurora 着色器 ISA。
 *
 * 支持的 GLSL 子集（固定绑定）：
 *   声明：uniform mat4 uMvp / vec3 uLight / float uAmbient；in|attribute / out|varying；
 *        局部 float/vec2/vec3/vec4；precision 行忽略。
 *   表达式：+ - *（含一元负）、括号、vec2/vec3/vec4 构造（1–4 个参数）、
 *        .x/.y/.z/.w/.r/.g/.b/.a/.rgb/.xyz、dot/normalize/max/min/mix/pow/length、
 *        abs/floor/fract/sqrt/sin/cos/clamp、texture2D/texture、mat4 * vec4。
 *   语句：赋值、if/else、常数次 for 循环（编译期展开）、discard;。
 *   不支持：while、变量次数循环、自定义函数、数组、矩阵除 MVP 外的乘法。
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
    char name[20];
    char params[3][16];
    int nparams;
    char ret[24];
    const char *body;      /* '{' 之后 */
    const char *end;       /* 匹配的 '}' 之后 */
} agfunc;

typedef struct {
    const char *p;
    aprog *out;
    int frag;
    agsym sym[48];
    int nsym;
    int used[16];
    int failed;
    int ret_reg;           /* 函数内 return 的落点，-1 表示不在函数里 */
    int depth;             /* 函数内联深度，防递归 */
    agfunc fn[6];
    int nfn;
    struct { char name[16]; int base; int len; } arr[4];
    int narr;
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
    for (;;) {
        if (isspace((unsigned char)*g->p)) { g->p++; continue; }
        if (g->p[0] == '/' && g->p[1] == '/') { while (*g->p && *g->p != '\n') g->p++; continue; }
        if (g->p[0] == '/' && g->p[1] == '*') {
            g->p += 2;
            while (*g->p && !(g->p[0] == '*' && g->p[1] == '/')) g->p++;
            if (*g->p) g->p += 2;
            continue;
        }
        if (*g->p == '#') { while (*g->p && *g->p != '\n') g->p++; continue; }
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
    if (!(isdigit((unsigned char)*g->p) || (*g->p == '.' && isdigit((unsigned char)g->p[1])))) return 0;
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
    for (int i = 0; i < g->nsym; i++) {
        if (!strcmp(g->sym[i].name, name)) { g->sym[i].reg = reg; return; }
    }
    if (g->nsym >= 48) return;
    snprintf(g->sym[g->nsym].name, sizeof(g->sym[0].name), "%s", name);
    g->sym[g->nsym].reg = reg;
    g->nsym++;
    if (reg >= 0 && reg < 16) g->used[reg] = 2;
}

static int alloc_reg(agctx *g)
{
    int lo = g->frag ? 4 : 5;
    for (int r = lo; r < 16; r++)
        if (!g->used[r]) { g->used[r] = 1; return r; }
    fail(g, "寄存器不够（表达式太深）");
    return 0;
}

static void maybe_free(agctx *g, int reg)
{
    if (reg > 0 && reg < 16 && g->used[reg] == 1) g->used[reg] = 0;
}

static void release_temps(agctx *g)
{
    for (int i = 0; i < 16; i++)
        if (g->used[i] == 1) g->used[i] = 0;
}

static int emit_imm(agctx *g, float x, float y, float z, float w)
{
    int d = alloc_reg(g);
    if (!d) return 0;
    a3d_prog_imm(g->out, AOP_IMM, d, 0, x, y, z, w);
    return d;
}

static int compile_expr(agctx *g);
static int parse_stmt(agctx *g, int in_func);
static int parse_body(agctx *g, int in_func);

static int compile_args(agctx *g, int *regs, int max)
{
    int n = 0;
    if (punct(g, ')')) return 0;
    do {
        int r = compile_expr(g);
        if (n < max) regs[n] = r;
        n++;
        skip(g);
    } while (punct(g, ','));
    punct(g, ')');
    return n > max ? max : n;
}

static int compile_call(agctx *g, const char *name)
{
    int a[8] = {0};
    int n = compile_args(g, a, 8);

    if (!strcmp(name, "vec2") || !strcmp(name, "vec3")) {
        if (n == 1) return a[0];
        if (n >= 2) {
            int d = emit_imm(g, 0, 0, 0, 0);
            for (int i = 0; i < n && i < 4; i++)
                a3d_prog_imm(g->out, AOP_INS, d, a[i], (float)i, 0, 0, 0);
            for (int i = 0; i < n; i++) maybe_free(g, a[i]);
            return d;
        }
        fail(g, "vec2/vec3 需要参数");
        return 0;
    }
    if (!strcmp(name, "vec4")) {
        if (n == 1) return a[0];
        if (n == 2) {
            int d = alloc_reg(g);
            if (!d) return 0;
            a3d_prog_push(g->out, AOP_BCW, d, a[0], a[1], 0);
            maybe_free(g, a[0]);
            maybe_free(g, a[1]);
            return d;
        }
        if (n >= 3) {
            int d = emit_imm(g, 0, 0, 0, 0);
            int one = -1;
            for (int i = 0; i < 4; i++) {
                if (i < n) {
                    a3d_prog_imm(g->out, AOP_INS, d, a[i], (float)i, 0, 0, 0);
                } else {
                    if (one < 0) one = emit_imm(g, 1, 1, 1, 1);
                    a3d_prog_imm(g->out, AOP_INS, d, one, (float)i, 0, 0, 0);
                }
            }
            for (int i = 0; i < n; i++) maybe_free(g, a[i]);
            return d;
        }
        fail(g, "vec4() 需要参数");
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
        maybe_free(g, a[0]);
        maybe_free(g, a[1]);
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
        maybe_free(g, a[0]);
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
        a3d_prog_push(g->out, AOP_SQRT, d, d, 0, 0);
        return d;
    }
    if (!strcmp(name, "abs") || !strcmp(name, "floor") || !strcmp(name, "fract") ||
        !strcmp(name, "sqrt") || !strcmp(name, "sin") || !strcmp(name, "cos")) {
        int d = alloc_reg(g);
        if (!d) return 0;
        int op = !strcmp(name, "abs") ? AOP_ABS : !strcmp(name, "floor") ? AOP_FLOOR :
                 !strcmp(name, "fract") ? AOP_FRAC : !strcmp(name, "sqrt") ? AOP_SQRT :
                 !strcmp(name, "sin") ? AOP_SIN : AOP_COS;
        a3d_prog_push(g->out, op, d, a[0], 0, 0);
        maybe_free(g, a[0]);
        return d;
    }
    if (!strcmp(name, "clamp")) {
        int t = alloc_reg(g);
        int d = alloc_reg(g);
        if (!t || !d) return 0;
        a3d_prog_push(g->out, AOP_MAX, t, a[0], a[1], 0);
        a3d_prog_push(g->out, AOP_MIN, d, t, a[2], 0);
        return d;
    }
    /* 用户自定义函数：找到定义就地内联 */
    for (int i = 0; i < g->nfn; i++) {
        if (strcmp(g->fn[i].name, name)) continue;
        if (g->fn[i].nparams != n) {
            fail(g, "函数参数个数不对");
            return 0;
        }
        if (g->depth > 3) {
            fail(g, "函数内联层数太深（可能递归）");
            return 0;
        }
        int old[3] = { -1, -1, -1 };
        int had[3] = { 0, 0, 0 };
        for (int k = 0; k < n; k++) {
            int ex = lookup(g, g->fn[i].params[k]);
            if (ex >= 0) { old[k] = ex; had[k] = 1; }
            bind(g, g->fn[i].params[k], a[k]);
        }
        int ret = alloc_reg(g);
        if (!ret) return 0;
        g->used[ret] = 2;                     /* 返回寄存器要钉住，别被语句末尾的临时回收扫掉 */
        const char *save_p = g->p;
        int save_ret = g->ret_reg;
        g->ret_reg = ret;
        g->depth++;
        g->p = g->fn[i].body;                 /* 指向 '{' 之后 */
        if (parse_body(g, 1) != 0) { g->depth--; g->ret_reg = save_ret; return 0; }
        g->depth--;
        g->ret_reg = save_ret;
        g->p = save_p;
        g->used[ret] = 1;
        for (int k = 0; k < n; k++) {
            if (had[k]) bind(g, g->fn[i].params[k], old[k]);
            else bind(g, g->fn[i].params[k], -1);
        }
        for (int k = 0; k < n; k++) maybe_free(g, a[k]);
        return ret;
    }
    char msg[64];
    snprintf(msg, sizeof(msg), "不支持的函数 %s", name);
    fail(g, msg);
    return 0;
}

static int compile_swizzle(agctx *g, int src)
{
    skip(g);
    if (*g->p != '.') return src;
    const char *p = g->p + 1;
    int idx[4], len = 0;
    while (len < 4) {
        char c = p[len];
        int k = (c == 'x' || c == 'r') ? 0 : (c == 'y' || c == 'g') ? 1 :
                (c == 'z' || c == 'b') ? 2 : (c == 'w' || c == 'a') ? 3 : -1;
        if (k < 0) break;
        idx[len++] = k;
    }
    if (!len) return src;
    g->p = p + len;
    if (len == 1) {                      /* 单分量广播 */
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_imm(g->out, AOP_SWZ, d, src, (float)idx[0], (float)idx[0], (float)idx[0], (float)idx[0]);
        return d;
    }
    int ident_ = 1;                      /* .xyz / .rgba 原样返回，省一条指令 */
    for (int i = 0; i < len; i++)
        if (idx[i] != i) ident_ = 0;
    if (ident_) return src;
    int d = alloc_reg(g);
    if (!d) return 0;
    a3d_prog_imm(g->out, AOP_SWZ, d, src,
                 (float)idx[0], (float)(len > 1 ? idx[1] : 0),
                 (float)(len > 2 ? idx[2] : 0), (float)(len > 3 ? idx[3] : 0));
    return d;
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
        int d = alloc_reg(g);
        if (!d) return 0;
        a3d_prog_push(g->out, AOP_NEG, d, r, 0, 0);
        maybe_free(g, r);
        return d;
    }
    float v;
    if (num(g, &v)) return emit_imm(g, v, v, v, v);

    char name[24];
    if (!ident(g, name, sizeof(name))) {
        fail(g, "表达式里出现无法识别的符号");
        return 0;
    }
    if (punct(g, '(')) return compile_call(g, name);

    skip(g);
    if (*g->p == '[') {
        g->p++;
        int idx = 0;
        skip(g);
        while (*g->p >= '0' && *g->p <= '9') idx = idx * 10 + (*g->p++ - '0');
        punct(g, ']');
        for (int i = 0; i < g->narr; i++) {
            if (strcmp(g->arr[i].name, name)) continue;
            if (idx < 0 || idx >= g->arr[i].len) { fail(g, "数组下标越界"); return 0; }
            return compile_swizzle(g, g->arr[i].base + idx);
        }
        fail(g, "没声明过的数组");
        return 0;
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

static int lvalue(agctx *g, const char *name)
{
    if (!strcmp(name, "gl_Position")) return 0;
    if (!strcmp(name, "gl_FragColor")) return 15;
    skip(g);                                  /* 数组元素当左值：acc[0] = ... */
    if (*g->p == '[') {
        g->p++;
        int idx = 0;
        skip(g);
        while (*g->p >= '0' && *g->p <= '9') idx = idx * 10 + (*g->p++ - '0');
        punct(g, ']');
        for (int i = 0; i < g->narr; i++)
            if (!strcmp(g->arr[i].name, name) && idx >= 0 && idx < g->arr[i].len)
                return g->arr[i].base + idx;
        return -1;
    }
    return lookup(g, name);
}

static int compile_cond(agctx *g)
{
    int a = compile_expr(g);
    skip(g);
    if (*g->p == '<' || *g->p == '>' || *g->p == '=' || *g->p == '!') {
        char op = *g->p++;
        int eq = 0;
        if (*g->p == '=') { g->p++; eq = 1; }
        int b = compile_expr(g);
        int d = alloc_reg(g);
        if (!d) return 0;
        if (op == '<' && !eq) {
            a3d_prog_push(g->out, AOP_CMP, d, a, b, 0);
        } else if (op == '>' && !eq) {
            a3d_prog_push(g->out, AOP_CMP, d, b, a, 0);
        } else if (eq) {
            int diff = alloc_reg(g);
            int ab = alloc_reg(g);
            int eps = emit_imm(g, 1e-6f, 0, 0, 0);
            a3d_prog_push(g->out, AOP_SUB, diff, a, b, 0);
            a3d_prog_push(g->out, AOP_ABS, ab, diff, 0, 0);
            a3d_prog_push(g->out, AOP_CMP, d, ab, eps, 0);
            if (op == '!') {
                int one = emit_imm(g, 1, 1, 1, 1);
                a3d_prog_push(g->out, AOP_SUB, d, one, d, 0);
            }
        } else if (op == '<') {          /* <= */
            int one = emit_imm(g, 1, 1, 1, 1);
            int less = alloc_reg(g);
            int diff = alloc_reg(g);
            a3d_prog_push(g->out, AOP_SUB, diff, b, a, 0);
            a3d_prog_push(g->out, AOP_CMP, less, diff, one, 0);
            a3d_prog_push(g->out, AOP_SUB, d, one, less, 0);
        } else {                          /* >= */
            int zero = emit_imm(g, 0, 0, 0, 0);
            int diff = alloc_reg(g);
            a3d_prog_push(g->out, AOP_SUB, diff, a, b, 0);
            a3d_prog_push(g->out, AOP_CMP, d, zero, diff, 0);
        }
        return d;
    }
    return a;
}

static int parse_if(agctx *g, int in_func)
{
    if (!punct(g, '(')) return -1;
    int cond = compile_cond(g);
    if (!punct(g, ')')) return -1;
    int d = alloc_reg(g);
    if (!d) return -1;
    a3d_prog_push(g->out, AOP_MOV, d, cond, 0, 0);
    a3d_prog_push(g->out, AOP_IF, 0, d, 0, 0);
    if (punct(g, '{')) {
        if (parse_body(g, in_func) != 0) return -1;
    } else if (parse_stmt(g, in_func) != 0) {
        return -1;
    }
    skip(g);
    char kw[16];
    const char *save = g->p;
    if (ident(g, kw, sizeof(kw)) && !strcmp(kw, "else")) {
        a3d_prog_push(g->out, AOP_ELSE, 0, 0, 0, 0);
        if (punct(g, '{')) {
            if (parse_body(g, in_func) != 0) return -1;
        } else if (parse_stmt(g, in_func) != 0) {
            return -1;
        }
    } else {
        g->p = save;
    }
    a3d_prog_push(g->out, AOP_ENDIF, 0, 0, 0, 0);
    release_temps(g);
    return 0;
}

static int parse_while(agctx *g, int in_func)
{
    /* 只支持"循环变量在一个已知区间里走到界"的写法：while (i < N) 常数展开 */
    if (!punct(g, '(')) return -1;
    char cond[64];
    int cn = 0;
    skip(g);
    while (*g->p && *g->p != ')' && cn + 1 < (int)sizeof(cond)) cond[cn++] = *g->p++;
    cond[cn] = 0;
    if (!punct(g, ')')) return -1;
    char var[24] = {0}, op[4] = {0};
    int limit = 0;
    if (sscanf(cond, " %23s %3s %d", var, op, &limit) < 3) {
        fail(g, "while 只支持 while (变量 比较 常数)");
        return -1;
    }
    int base = lookup(g, var);
    (void)base;
    const char *body = g->p;
    int count = limit > 16 ? 16 : (limit < 0 ? 0 : limit);
    for (int k = 0; k < count; k++) {
        g->p = body;
        int iv = emit_imm(g, (float)k, (float)k, (float)k, (float)k);
        bind(g, var, iv);
        if (punct(g, '{')) {
            if (parse_body(g, in_func) != 0) return -1;
        } else if (parse_stmt(g, in_func) != 0) {
            return -1;
        }
        release_temps(g);
    }
    return 0;
}

static int parse_for(agctx *g, int in_func)
{
    if (!punct(g, '(')) return -1;
    char type[16], var[24];
    if (!ident(g, type, sizeof(type))) return -1;
    if (!ident(g, var, sizeof(var))) return -1;
    if (!punct(g, '=')) return -1;
    float from = 0;
    if (!num(g, &from)) return -1;
    punct(g, ';');
    /* 条件段整段取出，允许 i < N / i <= N / i > N 三种写法 */
    char cond[64];
    int cn = 0;
    skip(g);
    while (*g->p && *g->p != ';' && cn + 1 < (int)sizeof(cond)) cond[cn++] = *g->p++;
    cond[cn] = 0;
    punct(g, ';');
    char lhs[24] = {0}, op[4] = {0};
    float to = 0;
    if (sscanf(cond, " %23s %3s %f", lhs, op, &to) < 3) return -1;
    while (*g->p && *g->p != ')') g->p++;
    punct(g, ')');
    int count = (op[0] == '>') ? (int)(from - to) : (int)(to - from);
    if (op[0] == '<' && op[1] == '=') count += 1;
    if (op[0] == '>' && op[1] == '=') count += 1;
    if (count <= 0 || count > 16) {
        fail(g, "只支持常数次、最多 16 次的 for 循环");
        return -1;
    }
    const char *body = g->p;
    for (int k = 0; k < count; k++) {
        g->p = body;
        int iv = emit_imm(g, from + k, from + k, from + k, from + k);
        bind(g, var, iv);
        if (punct(g, '{')) {
            if (parse_body(g, in_func) != 0) return -1;
        } else if (parse_stmt(g, in_func) != 0) {
            return -1;
        }
        release_temps(g);
    }
    return 0;
}

static int parse_stmt(agctx *g, int in_func)
{
    skip(g);
    char t[24];
    if (!ident(g, t, sizeof(t))) { g->p++; return 0; }

    if (!strcmp(t, "if")) return parse_if(g, in_func);
    if (!strcmp(t, "for")) return parse_for(g, in_func);
    if (!strcmp(t, "discard")) {
        int z = emit_imm(g, 0, 0, 0, 0);
        a3d_prog_push(g->out, AOP_KIL, 0, z, 0, 0);
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        return 0;
    }
    if (!strcmp(t, "return")) {
        int r = compile_expr(g);
        if (g->ret_reg >= 0 && !g->failed)
            a3d_prog_push(g->out, AOP_MOV, g->ret_reg, r, 0, 0);
        while (*g->p && *g->p != ';' && *g->p != '}') g->p++;
        if (*g->p == ';') g->p++;
        return 0;
    }
    if (!strcmp(t, "else")) {
        while (*g->p && *g->p != ';' && *g->p != '}') g->p++;
        if (*g->p == ';') g->p++;
        return 0;
    }
    if (!strcmp(t, "while")) return parse_while(g, in_func);
    if (!strcmp(t, "float") || !strcmp(t, "int") || !strcmp(t, "vec2") ||
        !strcmp(t, "vec3") || !strcmp(t, "vec4") || !strcmp(t, "mat4")) {
        char nm[24];
        if (!ident(g, nm, sizeof(nm))) return 0;
        if (punct(g, '[')) {                  /* 数组：编译期固定长度，索引必须是常数 */
            int len = 0;
            skip(g);
            while (*g->p >= '0' && *g->p <= '9') len = len * 10 + (*g->p++ - '0');
            punct(g, ']');
            if (len < 1 || len > 3 || g->narr >= 4) { fail(g, "数组只支持 1..3 个元素"); return 0; }
            int base = alloc_reg(g);
            if (!base) return 0;
            for (int k = 1; k < len; k++) alloc_reg(g);
            snprintf(g->arr[g->narr].name, 16, "%s", nm);
            g->arr[g->narr].base = base;
            g->arr[g->narr].len = len;
            g->narr++;
            while (*g->p && *g->p != ';') g->p++;
            punct(g, ';');
            return 0;
        }
        int reg = alloc_reg(g);
        bind(g, nm, reg);
        if (punct(g, '=')) {
            int r = compile_expr(g);
            a3d_prog_push(g->out, AOP_MOV, reg, r, 0, 0);
            maybe_free(g, r);
        }
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        return 0;
    }

    int dst = lvalue(g, t);
    if (dst == -1) {
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        return 0;
    }
    if (!punct(g, '=')) {
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        return 0;
    }
    const char *save = g->p;
    char maybe[24];
    if (ident(g, maybe, sizeof(maybe)) && !strcmp(maybe, "uMvp") && punct(g, '*')) {
        int v = compile_primary(g);
        int r = alloc_reg(g);
        if (!r) return 0;
        a3d_prog_push(g->out, AOP_MAT4, r, v, 0, 0);
        a3d_prog_push(g->out, AOP_MOV, dst, r, 0, 0);
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        release_temps(g);
        return 0;
    }
    g->p = save;
    int r = compile_expr(g);
    if (!g->failed) a3d_prog_push(g->out, AOP_MOV, dst, r, 0, 0);
    while (*g->p && *g->p != ';') g->p++;
    punct(g, ';');
    release_temps(g);
    return 0;
}

static int parse_body(agctx *g, int in_func)
{
    for (;;) {
        skip(g);
        if (*g->p == '}') { g->p++; return 0; }
        if (!*g->p) return 0;
        if (parse_stmt(g, in_func) != 0) return -1;
    }
}

static void parse_decl(agctx *g, const char *kind)
{
    if (!strcmp(kind, "precision")) {
        while (*g->p && *g->p != ';') g->p++;
        punct(g, ';');
        return;
    }
    char type[16], name[24];
    if (!ident(g, type, sizeof(type))) return;
    if (!ident(g, name, sizeof(name))) return;
    int reg = -1;
    if (!strcmp(name, "uLight")) reg = 13;
    else if (!strcmp(name, "uAmbient")) reg = 14;
    else if (!strcmp(name, "uMvp")) reg = -2;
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
        if (!strcmp(name, "vUv")) reg = 0;
        else if (!strcmp(name, "vNrm")) reg = 1;
        else if (!strcmp(name, "vCol")) reg = 3;
    }
    if (reg == -1) reg = alloc_reg(g);
    bind(g, name, reg);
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
    out->mat[0] = out->mat[5] = out->mat[10] = out->mat[15] = 1.0f;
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
            if (punct(&g, '(')) { while (*g.p && *g.p != ')') g.p++; punct(&g, ')'); }
            if (!punct(&g, '{')) continue;
            if (parse_body(&g, 1) != 0) { fail(&g, "语句解析失败"); break; }
            continue;
        }
        if (!strcmp(tok, "float") || !strcmp(tok, "vec2") || !strcmp(tok, "vec3") ||
            !strcmp(tok, "vec4")) {
            const char *save2 = g.p;
            char fname[24] = {0};
            if (ident(&g, fname, sizeof(fname)) && g.p[0] != 0) {
                skip(&g);
                if (*g.p == '(') {
                    g.p++;
                    agfunc fn;
                    memset(&fn, 0, sizeof(fn));
                    snprintf(fn.name, sizeof(fn.name), "%s", fname);
                    int np = 0;
                    skip(&g);
                    while (*g.p && *g.p != ')') {
                        char ty[12] = {0}, pn[16] = {0};
                        if (!ident(&g, ty, sizeof(ty))) { g.p++; continue; }
                        if (!ident(&g, pn, sizeof(pn))) break;
                        if (np < 3) snprintf(fn.params[np++], 16, "%s", pn);
                        skip(&g);
                        if (*g.p == ',') g.p++;
                    }
                    if (*g.p == ')') g.p++;
                    skip(&g);
                    if (*g.p == '{' && g.nfn < 6) {
                        g.p++;
                        fn.body = g.p;
                        fn.nparams = np;
                        snprintf(fn.ret, sizeof(fn.ret), "%s", tok);
                        int depth_ = 1;
                        while (*g.p && depth_ > 0) {
                            if (*g.p == '{') depth_++;
                            else if (*g.p == '}') depth_--;
                            g.p++;
                        }
                        fn.end = g.p;
                        g.fn[g.nfn++] = fn;
                        continue;
                    }
                }
            }
            g.p = save2;
            /* 不是函数定义：按普通声明处理 */
            parse_decl(&g, "local");
            continue;
        }
        if (!strcmp(tok, "uniform") || !strcmp(tok, "in") || !strcmp(tok, "out") ||
            !strcmp(tok, "attribute") || !strcmp(tok, "varying") ||
            !strcmp(tok, "precision") || !strcmp(tok, "const")) {
            parse_decl(&g, tok);
            continue;
        }
        while (*g.p && *g.p != ';' && *g.p != '}') g.p++;
        if (*g.p == ';') g.p++;
    }
    a3d_prog_push(out, AOP_END, 0, 0, 0, 0);
    return g.failed ? -1 : 0;
}

/* ---------------- TGSI ---------------- */

static int tgsi_reg(agctx *g, const char *tok)
{
    const char *br = strchr(tok, '[');
    if (!br) return -1;
    int n = atoi(br + 1);
    if (!strncmp(tok, "IN", 2)) return n;
    if (!strncmp(tok, "TEMP", 4)) return (g->frag ? 4 : 5) + n;
    if (!strncmp(tok, "OUT", 3)) return g->frag ? 15 : (n == 0 ? 0 : 7 + n);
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
    out->mat[0] = out->mat[5] = out->mat[10] = out->mat[15] = 1.0f;

    char buf[8192];
    snprintf(buf, sizeof(buf), "%s", src);
    char *line = strtok(buf, ";\n");
    while (line) {
        char op[24] = {0}, a1[32] = {0}, a2[32] = {0}, a3[32] = {0};
        int n = sscanf(line, " %23s %31s %31s %31s", op, a1, a2, a3);
        (void)a3;
        if (n >= 1 && strcmp(op, "DCL") && strcmp(op, "PROPERTY") &&
            strcmp(op, "IMM") && strcmp(op, "END") && strcmp(op, "DECL")) {
            if (!strcmp(op, "KIL")) {
                int r = tgsi_reg(&g, a1);
                a3d_prog_push(out, AOP_KIL, 0, r < 0 ? 0 : r, 0, 0);
                line = strtok(NULL, ";\n");
                continue;
            }
            int dst = -9, s0 = -9, s1 = -9;
            if (n >= 2) {
                char *comma = strchr(a1, ',');
                if (comma) *comma = 0;
                dst = tgsi_reg(&g, a1);
                if (comma && strchr(comma + 1, '[')) s0 = tgsi_reg(&g, comma + 1);
                if (n >= 3 && strchr(a2, '[')) s1 = tgsi_reg(&g, a2);
            }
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
            else if (!strcmp(op, "FSLT")) opc = AOP_CMP;
            else if (!strcmp(op, "ABS")) opc = AOP_ABS;
            else if (!strcmp(op, "FLR")) opc = AOP_FLOOR;
            else if (!strcmp(op, "FRC")) opc = AOP_FRAC;
            else if (!strcmp(op, "SIN")) opc = AOP_SIN;
            else if (!strcmp(op, "COS")) opc = AOP_COS;
            else if (!strcmp(op, "SLT")) opc = AOP_CMP;
            else if (!strcmp(op, "SGT")) opc = AOP_CMP;
            else if (!strcmp(op, "MAD")) {
                /* dst = a*b + c：拆成 MUL + ADD，寄存器复用 */
                int t = (dst & 15) == 15 ? 14 : 15;
                a3d_prog_push(out, AOP_MUL, t, s0, s1, 0);
                a3d_prog_push(out, AOP_ADD, dst, t, 0, 0);
                line = strtok(NULL, ";\n");
                continue;
            }
            else if (!strcmp(op, "LRP")) opc = AOP_LERP;
            else if (!strcmp(op, "POW")) opc = AOP_POW;
            else if (!strcmp(op, "EXP2")) opc = AOP_POW;
            else if (!strcmp(op, "LG2")) opc = AOP_SQRT;
            else if (!strcmp(op, "RSQ") || !strcmp(op, "RCC")) opc = AOP_SQRT;
            else if (!strcmp(op, "ROUND") || !strcmp(op, "TRUNC")) opc = AOP_FLOOR;
            else if (!strcmp(op, "SSG")) opc = AOP_CMP;
            else if (!strcmp(op, "SEQ") || !strcmp(op, "SNE")) opc = AOP_CMP;
            else if (!strcmp(op, "TXB") || !strcmp(op, "TXL")) opc = AOP_SAMPLE;
            else if (!strcmp(op, "NRM4")) opc = AOP_NRM;
            if (dst == -9) dst = 15;
            if (s0 == -9) s0 = 0;
            if (s1 == -9) s1 = 0;
            if (dst >= 0) a3d_prog_push(out, opc, dst, s0, s1, 0);
        }
        line = strtok(NULL, ";\n");
    }
    a3d_prog_push(out, AOP_END, 0, 0, 0, 0);
    return 0;
}