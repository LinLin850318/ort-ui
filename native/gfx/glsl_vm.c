/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * glsl_vm —— 片元着色器解释器（GLSL ES 子集）
 *
 * 目的：让客机的复杂着色器（if/else、for 循环、多步运算、swizzle、内建函数）
 * 也能在软件后端跑，而不是只认「纹理 × 颜色」这一种形态。
 *
 * 支持：
 *   - 变量声明（float / int / vec2 / vec3 / vec4）、赋值、复合赋值 += -= *= /=
 *   - if / else、for（次数上限 1024，防止死循环）、return 忽略
 *   - 三元 ?:、比较运算、逻辑 && ||
 *   - swizzle（.x .y .z .w .r .g .b .a .xy .rgb .rgba …）
 *   - 内建：texture2D/texture、mix、clamp、step、smoothstep、floor、ceil、fract、
 *           abs、min、max、pow、sqrt、sin、cos、dot、length、distance、normalize、mod、sign
 * 不支持：struct、数组、函数调用（除内建）、矩阵运算、discard
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <ctype.h>

#include "softgl.h"

/* ---------------- 词法 ---------------- */
typedef enum { T_EOF, T_NUM, T_ID, T_OP, T_PUNCT } TokKind;
typedef struct { TokKind k; double num; char s[64]; } Tok;

typedef struct {
    Tok *t;
    int n, cap, i;
} Lex;

static void lex_push(Lex *L, Tok t)
{
    if (L->n == L->cap) {
        L->cap = L->cap ? L->cap * 2 : 256;
        L->t = (Tok *)realloc(L->t, sizeof(Tok) * (size_t)L->cap);
    }
    L->t[L->n++] = t;
}

static int lex_all(const char *src, Lex *L)
{
    memset(L, 0, sizeof(*L));
    const char *p = src;
    while (*p) {
        if (isspace((unsigned char)*p)) { p++; continue; }
        if (p[0] == '/' && p[1] == '/') { while (*p && *p != '\n') p++; continue; }
        if (p[0] == '/' && p[1] == '*') { p += 2; while (*p && !(p[0] == '*' && p[1] == '/')) p++; if (*p) p += 2; continue; }
        if (isdigit((unsigned char)*p) || (*p == '.' && isdigit((unsigned char)p[1]))) {
            char *end = NULL;
            double v = strtod(p, &end);
            Tok t = { T_NUM, v, {0} };
            lex_push(L, t);
            if (end) p = end;
            while (*p && (isalpha((unsigned char)*p) || *p == '_')) p++;  /* 丢掉 1.0f 之类后缀 */
            continue;
        }
        if (isalpha((unsigned char)*p) || *p == '_') {
            int k = 0;
            Tok t; memset(&t, 0, sizeof(t));
            t.k = T_ID;
            while ((isalnum((unsigned char)*p) || *p == '_') && k < 63) t.s[k++] = *p++;
            t.s[k] = 0;
            lex_push(L, t);
            continue;
        }
        if (strchr("+-*/<>=!&|?:", *p)) {
            Tok t; memset(&t, 0, sizeof(t));
            t.k = T_OP;
            t.s[0] = *p++;
            if ((t.s[0] == '+' && *p == '+') || (t.s[0] == '-' && *p == '-')) {
                t.s[1] = *p++;
            } else if ((t.s[0] == '+' || t.s[0] == '-' || t.s[0] == '*' || t.s[0] == '/') && *p == '=') {
                /* 复合赋值必须合并成一个 token：否则 `a += 1` 会被拆成 a + = 1，
                   LHS 永远不被写回，循环累加结果恒为 0（早期就是这个 bug） */
                t.s[1] = *p++;
            } else if ((t.s[0] == '=' || t.s[0] == '<' || t.s[0] == '>' || t.s[0] == '!' || t.s[0] == '&' || t.s[0] == '|') && *p == '=') {
                t.s[1] = *p++;
            } else if (t.s[0] == '&' && *p == '&') t.s[1] = *p++;
            else if (t.s[0] == '|' && *p == '|') t.s[1] = *p++;
            lex_push(L, t);
            continue;
        }
        Tok t; memset(&t, 0, sizeof(t));
        t.k = T_PUNCT; t.s[0] = *p++;
        lex_push(L, t);
    }
    Tok eof; memset(&eof, 0, sizeof(eof)); eof.k = T_EOF;
    lex_push(L, eof);
    return 0;
}

/* ---------------- AST ---------------- */
typedef enum { N_NUM, N_VAR, N_SWZ, N_BIN, N_UN, N_CALL, N_TERN } NodeKind;
typedef struct Node {
    NodeKind k;
    double num;
    char name[64];
    int op;              /* 运算符编码 */
    struct Node *a, *b, *c;
    struct Node **arg;   /* 调用参数 */
    int narg;
    char swz[8];         /* swizzle 字符串 */
} Node;

typedef enum { S_DECL, S_EXPR, S_IF, S_FOR, S_BLOCK } StKind;
typedef struct Stmt {
    StKind k;
    char type[16];       /* 声明类型 */
    char name[64];
    Node *e;             /* 表达式 / 条件 / 初始化 */
    Node *inc;           /* for 自增 */
    struct Stmt *init;   /* for 初始化语句 */
    struct Stmt **body;  /* 块内语句 */
    int nbody;
    struct Stmt *els;    /* if 的 else 分支 */
} Stmt;

typedef struct GvProg {
    Stmt *main_body;
    int nbody;
    int ok;
} GvProg;

static Node *parse_expr(Lex *L, int prec);

static Node *mk(NodeKind k)
{
    Node *n = (Node *)calloc(1, sizeof(Node));
    n->k = k;
    return n;
}

/* 运算符优先级 */
static int op_prec(const char *s)
{
    if (!strcmp(s, "=") || !strcmp(s, "+=") || !strcmp(s, "-=") || !strcmp(s, "*=") || !strcmp(s, "/=")) return 1;
    if (!strcmp(s, "||")) return 2;
    if (!strcmp(s, "&&")) return 3;
    if (!strcmp(s, "==") || !strcmp(s, "!=")) return 4;
    if (!strcmp(s, "<") || !strcmp(s, ">") || !strcmp(s, "<=") || !strcmp(s, ">=")) return 5;
    if (!strcmp(s, "+") || !strcmp(s, "-")) return 6;
    if (!strcmp(s, "*") || !strcmp(s, "/")) return 7;
    return 0;
}

static int op_code(const char *s)
{
    if (!strcmp(s, "+")) return 1;
    if (!strcmp(s, "-")) return 2;
    if (!strcmp(s, "*")) return 3;
    if (!strcmp(s, "/")) return 4;
    if (!strcmp(s, "<")) return 5;
    if (!strcmp(s, ">")) return 6;
    if (!strcmp(s, "<=")) return 7;
    if (!strcmp(s, ">=")) return 8;
    if (!strcmp(s, "==")) return 9;
    if (!strcmp(s, "!=")) return 10;
    if (!strcmp(s, "&&")) return 11;
    if (!strcmp(s, "||")) return 12;
    if (!strcmp(s, "=")) return 13;
    if (!strcmp(s, "+=")) return 14;
    if (!strcmp(s, "-=")) return 15;
    if (!strcmp(s, "*=")) return 16;
    if (!strcmp(s, "/=")) return 17;
    return 0;
}

static Node *parse_primary(Lex *L)
{
    if (L->i >= L->n) return mk(N_NUM);
    Tok t = L->t[L->i];
    if (t.k == T_NUM) {
        L->i++;
        Node *n = mk(N_NUM);
        n->num = t.num;
        return n;
    }
    if (t.k == T_ID) {
        L->i++;
        /* 调用 */
        if (L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == '(') {
            L->i++;
            Node *n = mk(N_CALL);
            snprintf(n->name, sizeof(n->name), "%s", t.s);
            n->arg = NULL;
            while (L->t[L->i].k != T_EOF && !(L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == ')')) {
                Node *a = parse_expr(L, 1);
                n->arg = (Node **)realloc(n->arg, sizeof(Node *) * (size_t)(n->narg + 1));
                n->arg[n->narg++] = a;
                if (L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == ',') L->i++;
            }
            if (L->t[L->i].s[0] == ')') L->i++;
            return n;
        }
        Node *n = mk(N_VAR);
        snprintf(n->name, sizeof(n->name), "%s", t.s);
        if (L->t[L->i].k == T_OP && (!strcmp(L->t[L->i].s, "++") || !strcmp(L->t[L->i].s, "--"))) {
            int inc = !strcmp(L->t[L->i].s, "++");
            L->i++;
            Node *one = mk(N_NUM);
            one->num = 1;
            Node *b = mk(N_BIN);
            b->op = inc ? 14 : 15;      /* i += 1 / i -= 1 */
            b->a = n;
            b->b = one;
            return b;
        }
        /* swizzle */
        if (L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == '.') {
            L->i++;
            if (L->t[L->i].k == T_ID) {
                snprintf(n->swz, sizeof(n->swz), "%s", L->t[L->i].s);
                L->i++;
                n->k = N_SWZ;
            }
        }
        return n;
    }
    if (t.k == T_PUNCT && t.s[0] == '(') {
        L->i++;
        Node *e = parse_expr(L, 1);
        if (L->t[L->i].s[0] == ')') L->i++;
        return e;
    }
    if (t.k == T_OP && (!strcmp(t.s, "-") || !strcmp(t.s, "!"))) {
        L->i++;
        Node *n = mk(N_UN);
        n->op = !strcmp(t.s, "-") ? 1 : 2;
        n->a = parse_primary(L);
        return n;
    }
    L->i++;
    return mk(N_NUM);
}

static Node *parse_expr(Lex *L, int prec)
{
    Node *left = parse_primary(L);
    for (;;) {
        Tok t = L->t[L->i];
        if (t.k != T_OP) break;
        int p = op_prec(t.s);
        if (p == 0 || p < prec) break;
        int code = op_code(t.s);
        L->i++;
        Node *right = parse_expr(L, p + (p == 1 ? 0 : 1));
        Node *bin = mk(N_BIN);
        bin->op = code;
        bin->a = left;
        bin->b = right;
        left = bin;
    }
    /* 三元 */
    if (L->t[L->i].k == T_OP && !strcmp(L->t[L->i].s, "?")) {
        L->i++;
        Node *n = mk(N_TERN);
        n->a = left;
        n->b = parse_expr(L, 1);
        if (L->t[L->i].k == T_OP && !strcmp(L->t[L->i].s, ":")) L->i++;
        n->c = parse_expr(L, 1);
        return n;
    }
    return left;
}

static Stmt *parse_stmt(Lex *L);

static Stmt *parse_block(Lex *L)
{
    Stmt *blk = (Stmt *)calloc(1, sizeof(Stmt));
    blk->k = S_BLOCK;
    while (L->t[L->i].k != T_EOF && !(L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == '}')) {
        Stmt *s = parse_stmt(L);
        if (!s) break;
        blk->body = (Stmt **)realloc(blk->body, sizeof(Stmt *) * (size_t)(blk->nbody + 1));
        blk->body[blk->nbody++] = s;
    }
    if (L->t[L->i].s[0] == '}') L->i++;
    return blk;
}

static int is_type(const char *s)
{
    return !strcmp(s, "float") || !strcmp(s, "int") || !strcmp(s, "vec2") ||
           !strcmp(s, "vec3") || !strcmp(s, "vec4") || !strcmp(s, "bool") ||
           !strcmp(s, "lowp") || !strcmp(s, "mediump") || !strcmp(s, "highp") ||
           !strcmp(s, "const");
}

static Stmt *parse_stmt(Lex *L)
{
    Tok t = L->t[L->i];
    if (t.k == T_PUNCT && t.s[0] == '{') { L->i++; return parse_block(L); }
    if (t.k == T_ID && !strcmp(t.s, "if")) {
        L->i++;
        Stmt *s = (Stmt *)calloc(1, sizeof(Stmt));
        s->k = S_IF;
        if (L->t[L->i].s[0] == '(') L->i++;
        s->e = parse_expr(L, 1);
        if (L->t[L->i].s[0] == ')') L->i++;
        s->body = (Stmt **)malloc(sizeof(Stmt *));
        s->body[0] = parse_stmt(L);
        s->nbody = 1;
        if (L->t[L->i].k == T_ID && !strcmp(L->t[L->i].s, "else")) {
            L->i++;
            s->els = parse_stmt(L);
        }
        return s;
    }
    if (t.k == T_ID && !strcmp(t.s, "for")) {
        L->i++;
        Stmt *s = (Stmt *)calloc(1, sizeof(Stmt));
        s->k = S_FOR;
        if (L->t[L->i].s[0] == '(') L->i++;
        if (!(L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == ';')) s->init = parse_stmt(L);
        else L->i++;
        s->e = parse_expr(L, 1);
        if (L->t[L->i].s[0] == ';') L->i++;
        s->inc = parse_expr(L, 1);
        if (L->t[L->i].s[0] == ')') L->i++;
        s->body = (Stmt **)malloc(sizeof(Stmt *));
        s->body[0] = parse_stmt(L);
        s->nbody = 1;
        return s;
    }
    if (t.k == T_ID && (!strcmp(t.s, "return") || !strcmp(t.s, "discard"))) {
        L->i++;
        while (L->t[L->i].k != T_EOF && !(L->t[L->i].k == T_PUNCT && L->t[L->i].s[0] == ';')) L->i++;
        if (L->t[L->i].s[0] == ';') L->i++;
        return NULL;                     /* 忽略 */
    }
    /* 声明 */
    if (t.k == T_ID && is_type(t.s)) {
        char type[16] = {0};
        while (L->t[L->i].k == T_ID && is_type(L->t[L->i].s)) {
            snprintf(type, sizeof(type), "%s", L->t[L->i].s);
            L->i++;
        }
        if (L->t[L->i].k != T_ID) { L->i++; return NULL; }
        Stmt *s = (Stmt *)calloc(1, sizeof(Stmt));
        s->k = S_DECL;
        snprintf(s->type, sizeof(s->type), "%s", type);
        snprintf(s->name, sizeof(s->name), "%s", L->t[L->i].s);
        L->i++;
        if (L->t[L->i].k == T_OP && !strcmp(L->t[L->i].s, "=")) {
            L->i++;
            s->e = parse_expr(L, 1);
        }
        if (L->t[L->i].s[0] == ';') L->i++;
        return s;
    }
    /* 表达式语句 */
    Stmt *s = (Stmt *)calloc(1, sizeof(Stmt));
    s->k = S_EXPR;
    s->e = parse_expr(L, 1);
    if (L->t[L->i].s[0] == ';') L->i++;
    return s;
}

/* ---------------- 求值 ---------------- */
typedef struct { float x, y, z, w; int n; } V4;   /* n 表示有效分量数 */

typedef struct { char name[64]; V4 v; } Sym;

typedef struct {
    Sym sym[96];
    int nsym;
    const V4 *uv;         /* varying：纹理坐标 */
    int tex_slot;
    int steps;
    int discard;
} Ctx;

static V4 v4s(float s) { V4 r = { s, s, s, s, 1 }; return r; }
static V4 v4f(float x, float y, float z, float w, int n) { V4 r = { x, y, z, w, n }; return r; }

static float vget(const V4 *v, int i)
{
    switch (i) { case 0: return v->x; case 1: return v->y; case 2: return v->z; default: return v->w; }
}

static int swz_index(char c)
{
    switch (c) {
    case 'x': case 'r': case 's': return 0;
    case 'y': case 'g': case 't': return 1;
    case 'z': case 'b': case 'p': return 2;
    case 'w': case 'a': case 'q': return 3;
    }
    return -1;
}

static V4 apply_swz(V4 v, const char *swz)
{
    int n = (int)strlen(swz);
    if (n <= 0 || n > 4) return v;
    V4 r = { 0, 0, 0, 0, n };
    float out[4] = {0, 0, 0, 0};
    for (int i = 0; i < n && i < 4; i++) {
        int idx = swz_index(swz[i]);
        out[i] = idx < 0 ? 0 : vget(&v, idx);
    }
    r.x = out[0]; r.y = out[1]; r.z = out[2]; r.w = out[3];
    return r;
}

static V4 *lookup(Ctx *c, const char *name)
{
    for (int i = c->nsym - 1; i >= 0; i--) if (!strcmp(c->sym[i].name, name)) return &c->sym[i].v;
    return NULL;
}

static V4 *declare(Ctx *c, const char *name)
{
    V4 *e = lookup(c, name);
    if (e) return e;
    if (c->nsym >= 96) return NULL;
    snprintf(c->sym[c->nsym].name, sizeof(c->sym[c->nsym].name), "%s", name);
    c->sym[c->nsym].v = v4s(0);
    return &c->sym[c->nsym++].v;
}

/* 由 gles2_soft.c 提供的采样与 uniform 查询 */
extern uint32_t sg_sample_slot(int slot, float u, float v);
extern int sg_uniform_by_name(const char *name, float out[4]);

static V4 eval(Node *n, Ctx *c);

static V4 eval_call(const char *fn, Node **arg, int narg, Ctx *c)
{
    V4 a = narg > 0 ? eval(arg[0], c) : v4s(0);
    V4 b = narg > 1 ? eval(arg[1], c) : v4s(0);
    V4 d = narg > 2 ? eval(arg[2], c) : v4s(0);

    if (!strcmp(fn, "texture2D") || !strcmp(fn, "texture")) {
        /* 采样器统一取当前绑定的纹理槽 */
        uint32_t px = sg_sample_slot(c->tex_slot, a.x, a.y);
        return v4f((float)(px & 0xFF) / 255.0f, (float)((px >> 8) & 0xFF) / 255.0f,
                   (float)((px >> 16) & 0xFF) / 255.0f, (float)((px >> 24) & 0xFF) / 255.0f, 4);
    }
    if (!strcmp(fn, "mix")) {
        /* mix(x, y, t)：t 是标量 */
        float t = d.x;
        float r[4];
        for (int i = 0; i < 4; i++) {
            float x = vget(&a, a.n == 1 ? 0 : i), y = vget(&b, b.n == 1 ? 0 : i);
            r[i] = x + (y - x) * t;
        }
        return v4f(r[0], r[1], r[2], r[3], 4);
    }
    if (!strcmp(fn, "clamp"))
        return v4f(fminf(fmaxf(a.x, b.x), d.x), fminf(fmaxf(a.y, b.y), d.y),
                   fminf(fmaxf(a.z, b.z), d.z), fminf(fmaxf(a.w, b.w), d.w), 4);
    if (!strcmp(fn, "step")) {
        /* step(edge, x) */
        float e = a.x;
        return v4f(b.x < e ? 0.0f : 1.0f, b.y < e ? 0.0f : 1.0f,
                   b.z < e ? 0.0f : 1.0f, b.w < e ? 0.0f : 1.0f, 4);
    }
    if (!strcmp(fn, "smoothstep")) {
        /* smoothstep(e0, e1, x) */
        float e0 = a.x, e1 = b.x;
        float t = (e1 - e0) == 0 ? 0 : (d.x - e0) / (e1 - e0);
        if (t < 0) t = 0; if (t > 1) t = 1;
        float s = t * t * (3 - 2 * t);
        return v4s(s);
    }
    if (!strcmp(fn, "floor")) return v4f(floorf(a.x), floorf(a.y), floorf(a.z), floorf(a.w), a.n);
    if (!strcmp(fn, "ceil")) return v4f(ceilf(a.x), ceilf(a.y), ceilf(a.z), ceilf(a.w), a.n);
    if (!strcmp(fn, "fract")) return v4f(a.x - floorf(a.x), a.y - floorf(a.y), a.z - floorf(a.z), a.w - floorf(a.w), a.n);
    if (!strcmp(fn, "abs")) return v4f(fabsf(a.x), fabsf(a.y), fabsf(a.z), fabsf(a.w), a.n);
    if (!strcmp(fn, "min")) return v4f(fminf(a.x, b.x), fminf(a.y, b.y), fminf(a.z, b.z), fminf(a.w, b.w), a.n);
    if (!strcmp(fn, "max")) return v4f(fmaxf(a.x, b.x), fmaxf(a.y, b.y), fmaxf(a.z, b.z), fmaxf(a.w, b.w), a.n);
    if (!strcmp(fn, "pow")) return v4f(powf(a.x, b.x), powf(a.y, b.y), powf(a.z, b.z), powf(a.w, b.w), a.n);
    if (!strcmp(fn, "sqrt")) return v4f(sqrtf(a.x), sqrtf(a.y), sqrtf(a.z), sqrtf(a.w), a.n);
    if (!strcmp(fn, "sin")) return v4f(sinf(a.x), sinf(a.y), sinf(a.z), sinf(a.w), a.n);
    if (!strcmp(fn, "cos")) return v4f(cosf(a.x), cosf(a.y), cosf(a.z), cosf(a.w), a.n);
    if (!strcmp(fn, "mod")) return v4f(a.x - b.x * floorf(a.x / (b.x == 0 ? 1 : b.x)), 0, 0, 0, 1);
    if (!strcmp(fn, "sign")) return v4f(a.x > 0 ? 1 : (a.x < 0 ? -1 : 0), 0, 0, 0, 1);
    if (!strcmp(fn, "dot")) return v4s(a.x * b.x + a.y * b.y + a.z * b.z);
    if (!strcmp(fn, "length")) return v4s(sqrtf(a.x * a.x + a.y * a.y + a.z * a.z));
    if (!strcmp(fn, "distance")) {
        float dx = a.x - b.x, dy = a.y - b.y, dz = a.z - b.z;
        return v4s(sqrtf(dx * dx + dy * dy + dz * dz));
    }
    if (!strcmp(fn, "normalize")) {
        float l = sqrtf(a.x * a.x + a.y * a.y + a.z * a.z);
        if (l == 0) return a;
        return v4f(a.x / l, a.y / l, a.z / l, a.w, a.n);
    }
    /* 类型构造：vec4(...) / vec3(...) / float(...) */
    if (!strncmp(fn, "vec", 3)) {
        int want = fn[3] - '0';
        float out[4] = {0, 0, 0, 0};
        int oi = 0;
        for (int i = 0; i < narg && oi < want; i++) {
            V4 v = eval(arg[i], c);
            for (int k = 0; k < 4 && oi < want; k++) {
                if (k >= v.n && v.n > 1) break;
                out[oi++] = vget(&v, k);
                if (v.n == 1) break;
            }
        }
        return v4f(out[0], out[1], out[2], out[3], want);
    }
    if (!strcmp(fn, "float") || !strcmp(fn, "int")) return v4s(a.x);
    return a;
}

static V4 binop(int op, V4 a, V4 b)
{
    if (op >= 5 && op <= 12) {
        float x = a.x, y = b.x;
        int r = 0;
        switch (op) {
        case 5: r = x < y; break;
        case 6: r = x > y; break;
        case 7: r = x <= y; break;
        case 8: r = x >= y; break;
        case 9: r = x == y; break;
        case 10: r = x != y; break;
        case 11: r = (x != 0) && (y != 0); break;
        case 12: r = (x != 0) || (y != 0); break;
        }
        return v4s(r ? 1.0f : 0.0f);
    }
    V4 r = { 0, 0, 0, 0, 4 };
    int n = a.n > b.n ? a.n : b.n;
    if (a.n == 1) n = b.n;
    if (b.n == 1) n = a.n;
    r.n = n;
    float *dst = &r.x;
    for (int i = 0; i < 4; i++) {
        float x = vget(&a, a.n == 1 ? 0 : i);
        float y = vget(&b, b.n == 1 ? 0 : i);
        float v = 0;
        switch (op) {
        case 1: v = x + y; break;
        case 2: v = x - y; break;
        case 3: v = x * y; break;
        case 4: v = y == 0 ? 0 : x / y; break;
        default: v = x; break;
        }
        dst[i] = v;
    }
    return r;
}

static V4 eval(Node *n, Ctx *c)
{
    if (!n) return v4s(0);
    switch (n->k) {
    case N_NUM: return v4s((float)n->num);
    case N_VAR: {
        V4 *v = lookup(c, n->name);
        if (v) return *v;
        if (!strcmp(n->name, "gl_FragCoord")) return v4f(c->uv ? c->uv->x : 0, c->uv ? c->uv->y : 0, 0, 1, 4);
        float u[4] = {0, 0, 0, 1};
        if (sg_uniform_by_name(n->name, u)) return v4f(u[0], u[1], u[2], u[3], 4);
        return v4s(0);
    }
    case N_SWZ: {
        V4 base;
        V4 *v = lookup(c, n->name);
        if (v) base = *v;
        else {
            float u[4] = {0, 0, 0, 1};
            sg_uniform_by_name(n->name, u);
            base = v4f(u[0], u[1], u[2], u[3], 4);
        }
        return apply_swz(base, n->swz);
    }
    case N_UN: {
        V4 a = eval(n->a, c);
        if (n->op == 1) return v4f(-a.x, -a.y, -a.z, -a.w, a.n);
        return v4s(a.x == 0 ? 1.0f : 0.0f);
    }
    case N_BIN: {
        if (n->op == 13 || n->op == 14 || n->op == 15 || n->op == 16 || n->op == 17) {
            /* 赋值 */
            V4 rhs = eval(n->b, c);
            const char *nm = n->a ? n->a->name : "";
            V4 *slot = declare(c, nm);
            if (!slot) return rhs;
            if (n->op == 13) *slot = rhs;
            else if (n->op == 14) *slot = binop(1, *slot, rhs);
            else if (n->op == 15) *slot = binop(2, *slot, rhs);
            else if (n->op == 16) *slot = binop(3, *slot, rhs);
            else *slot = binop(4, *slot, rhs);
            return *slot;
        }
        return binop(n->op, eval(n->a, c), eval(n->b, c));
    }
    case N_TERN: {
        V4 cond = eval(n->a, c);
        return cond.x != 0 ? eval(n->b, c) : eval(n->c, c);
    }
    case N_CALL:
        return eval_call(n->name, n->arg, n->narg, c);
    }
    return v4s(0);
}

/* 语句执行 */
static void run(Stmt *s, Ctx *c);

static void run_list(Stmt **list, int n, Ctx *c)
{
    for (int i = 0; i < n; i++) {
        run(list[i], c);
        if (c->discard) return;
    }
}

static void run(Stmt *s, Ctx *c)
{
    if (!s || c->discard) return;
    if (++c->steps > 200000) { c->discard = 1; return; }
    switch (s->k) {
    case S_BLOCK: run_list(s->body, s->nbody, c); break;
    case S_DECL: {
        V4 *slot = declare(c, s->name);
        if (slot) *slot = s->e ? eval(s->e, c) : v4s(0);
        break;
    }
    case S_EXPR: eval(s->e, c); break;
    case S_IF: {
        V4 cond = eval(s->e, c);
        if (cond.x != 0) { if (s->nbody) run(s->body[0], c); }
        else if (s->els) run(s->els, c);
        break;
    }
    case S_FOR: {
        if (s->init) run(s->init, c);
        for (int it = 0; it < 1024; it++) {
            V4 cond = eval(s->e, c);
            if (cond.x == 0) break;
            if (s->nbody) run(s->body[0], c);
            if (c->discard) break;
            if (s->inc) eval(s->inc, c);
        }
        break;
    }
    }
}

/* ---------------- 对外接口 ---------------- */
GvProg *gv_compile(const char *fs_src)
{
    /* 只取 main() 的函数体 */
    const char *p = strstr(fs_src, "main");
    if (!p) return NULL;
    const char *brace = strchr(p, '{');
    if (!brace) return NULL;
    int depth = 0;
    const char *end = brace;
    for (; *end; end++) {
        if (*end == '{') depth++;
        else if (*end == '}') { depth--; if (depth == 0) break; }
    }
    if (depth != 0) return NULL;
    size_t len = (size_t)(end - brace);
    char *body = (char *)malloc(len - 1);
    memcpy(body, brace + 1, len - 1);
    body[len - 2] = 0;

    Lex L;
    lex_all(body, &L);
    GvProg *prog = (GvProg *)calloc(1, sizeof(GvProg));
    prog->main_body = parse_block(&L);
    prog->nbody = prog->main_body->nbody;
    prog->ok = prog->nbody > 0;
    free(body);
    free(L.t);
    return prog;
}

int gv_ok(GvProg *p) { return p && p->ok; }
void gv_free(GvProg *p) { if (p) free(p); }

/* 求值一个像素；返回 RGBA8888 */
uint32_t gv_eval_pixel(GvProg *p, float u, float v, int tex_slot)
{
    if (!p || !p->ok) return 0xFF000000u;
    Ctx c;
    memset(&c, 0, sizeof(c));
    V4 uv = { u, v, 0, 1, 2 };
    c.uv = &uv;
    c.tex_slot = tex_slot;
    /* 常见 varying 命名都放进去，客机着色器不必改 */
    const char *varyings[] = { "v_texcoord", "v_texCoord", "vTexCoord", "v_uv", "uv",
                               "v_coord", "v_texcoords", "texture_coord", "v_st", "v_tc", NULL };
    for (int i = 0; varyings[i]; i++) {
        V4 *slot = declare(&c, varyings[i]);
        if (slot) *slot = uv;
    }
    run_list(p->main_body->body, p->main_body->nbody, &c);
    V4 *fc = lookup(&c, "gl_FragColor");
    V4 out = fc ? *fc : v4s(0);
    float r = out.x, g = out.y, b = out.z, a = out.w;
    if (r < 0) r = 0; if (r > 1) r = 1;
    if (g < 0) g = 0; if (g > 1) g = 1;
    if (b < 0) b = 0; if (b > 1) b = 1;
    if (a < 0) a = 0; if (a > 1) a = 1;
    return (uint32_t)(r * 255) | ((uint32_t)(g * 255) << 8) |
           ((uint32_t)(b * 255) << 16) | ((uint32_t)(a * 255) << 24);
}