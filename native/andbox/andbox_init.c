/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * andbox_init —— 容器里的 init。
 *
 * Android 的 init 做的事：解析 init.rc、建目录、写属性、开 socket、按 class 拉服务、
 * 服务死了再拉起来。无 root 的应用不能挂 mount namespace，所以服务不是直接 exec，
 * 而是交给 andbox（ptrace 路径改写）拉起，guest 看到的 /system 才是盒子里的。
 *
 * 用法:
 *   andbox_init <盒子根> [--dry] [--report <文件>] [--andbox <andbox 路径>]
 *
 * 只实现 Android init 语言里真正影响"能不能起来"的那部分：
 *   service <name> <path> [args]      class/oneshot/disabled/socket/env/user/seclabel
 *   on <trigger> ...                  start / class_start / class_stop / exec /
 *                                     mkdir / chmod / write / setprop / export /
 *                                     symlink / wait / trigger
 *   import <file>
 * 属性触发器（on property:xxx=yyy）只登记不执行，等服务起来后由 guest 自己触发。
 *
 * 结束条件：所有 oneshot 完成且非 oneshot 服务稳定运行，或收到 SIGTERM/SIGINT。
 * 退出码 0 表示至少拉起过一个服务且没有立即全灭。
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <stdarg.h>
#include <ctype.h>
#include <errno.h>
#include <unistd.h>
#include <fcntl.h>
#include <signal.h>
#include <time.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/un.h>

#define MAX_SERVICES 64
#define MAX_ACTIONS  64
#define MAX_CMDS     256
#define MAX_ARGS     16

struct cmd {
    char *name;
    char *args[8];
    int nargs;
};

struct service {
    char *name;
    char *path;
    char *args[MAX_ARGS];
    int nargs;
    char *cls;
    char *user, *group, *seclabel;
    char *sock_name, *sock_type;
    char *env[MAX_ARGS];
    int nenv;
    int oneshot, disabled, critical;
    int started, done, failures, need_trace;
    pid_t pid;
    time_t next_try;
    time_t start_time;
    int sock_fd;
};

struct action {
    char *trigger;
    struct cmd cmds[MAX_CMDS];
    int ncmds;
};

static struct service g_svc[MAX_SERVICES];
static int g_nsvc;
static int g_miss, g_fail;
static struct action g_act[MAX_ACTIONS];
static int g_nact;

static char *g_root;
static char *g_andbox;
static int g_dry;
static int g_trace;      /* 强制 ptrace 模式（nexec）；默认走 LD_PRELOAD 路径改写 */
static int g_jobs;       /* 同时启动的服务数上限，0=不限 */
static int g_running;    /* 当前存活的服务进程数 */
static FILE *g_report;
static volatile sig_atomic_t g_stop;

static void on_signal(int sig) { (void)sig; g_stop = 1; }

static void say(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stdout, fmt, ap);
    va_end(ap);
    fputc('\n', stdout);
    fflush(stdout);
    if (g_report) {
        va_start(ap, fmt);
        vfprintf(g_report, fmt, ap);
        va_end(ap);
        fputc('\n', g_report);
        fflush(g_report);
    }
}

static char *xstrdup(const char *s) { return s ? strdup(s) : NULL; }

/* 把 guest 路径落到盒子里。 */
static void box_path(const char *guest, char *out, size_t n)
{
    if (guest[0] == '/') snprintf(out, n, "%s%s", g_root, guest);
    else snprintf(out, n, "%s/%s", g_root, guest);
}

static int mkdir_p(const char *path, mode_t mode)
{
    char tmp[4096];
    snprintf(tmp, sizeof tmp, "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        if (mkdir(tmp, mode) != 0 && errno != EEXIST) { *p = '/'; return -1; }
        *p = '/';
    }
    if (mkdir(tmp, mode) != 0 && errno != EEXIST) return -1;
    return 0;
}

/* ---------------- 解析 ---------------- */

static struct service *svc_new(const char *name, const char *path)
{
    if (g_nsvc >= MAX_SERVICES) return NULL;
    struct service *s = &g_svc[g_nsvc++];
    memset(s, 0, sizeof *s);
    s->name = xstrdup(name);
    s->path = xstrdup(path);
    s->sock_fd = -1;
    return s;
}

static struct service *svc_find(const char *name)
{
    for (int i = 0; i < g_nsvc; i++)
        if (strcmp(g_svc[i].name, name) == 0) return &g_svc[i];
    return NULL;
}

static struct action *act_find_or_new(const char *trigger)
{
    for (int i = 0; i < g_nact; i++)
        if (strcmp(g_act[i].trigger, trigger) == 0) return &g_act[i];
    if (g_nact >= MAX_ACTIONS) return NULL;
    struct action *a = &g_act[g_nact++];
    memset(a, 0, sizeof *a);
    a->trigger = xstrdup(trigger);
    return a;
}

static void svc_add_option(struct service *s, char **tok, int ntok)
{
    const char *k = tok[0];
    if (!strcmp(k, "class") && ntok >= 2) s->cls = xstrdup(tok[1]);
    else if (!strcmp(k, "user") && ntok >= 2) s->user = xstrdup(tok[1]);
    else if (!strcmp(k, "group") && ntok >= 2) s->group = xstrdup(tok[1]);
    else if (!strcmp(k, "seclabel") && ntok >= 2) s->seclabel = xstrdup(tok[1]);
    else if (!strcmp(k, "oneshot")) s->oneshot = 1;
    else if (!strcmp(k, "disabled")) s->disabled = 1;
    else if (!strcmp(k, "critical")) s->critical = 1;
    else if (!strcmp(k, "socket") && ntok >= 3) {
        s->sock_name = xstrdup(tok[1]);
        s->sock_type = xstrdup(tok[2]);
    } else if (!strcmp(k, "env") && ntok >= 3 && s->nenv < MAX_ARGS) {
        char buf[512];
        snprintf(buf, sizeof buf, "%s=%s", tok[1], tok[2]);
        s->env[s->nenv++] = xstrdup(buf);
    }
    /* 其余选项（capabilities、rlimit、writepid…）对启动无决定性影响，忽略。 */
}

static int split(char *line, char **tok, int max)
{
    int n = 0;
    char *p = line;
    while (*p && n < max) {
        while (*p == ' ' || *p == '\t' || *p == '\r') p++;
        if (!*p) break;
        tok[n++] = p;
        while (*p && *p != ' ' && *p != '\t' && *p != '\r') p++;
        if (*p) *p++ = 0;
    }
    return n;
}

static void parse_file(const char *path, int depth);

static void parse_line(char *raw, struct service **cur_svc, struct action **cur_act, int depth)
{
    char *hash = strchr(raw, '#');
    if (hash) *hash = 0;
    /* 缩进判断：服务/动作块的子行 */
    int indented = (raw[0] == ' ' || raw[0] == '\t');

    char *line = raw;
    while (*line == ' ' || *line == '\t' || *line == '\r') line++;
    if (!*line) return;

    char *tok[16];
    int n = split(line, tok, 16);
    if (n == 0) return;

    if (!strcmp(tok[0], "service") && n >= 3) {
        *cur_svc = svc_new(tok[1], tok[2]);
        *cur_act = NULL;
        if (*cur_svc) {
            for (int i = 3; i < n && (*cur_svc)->nargs < MAX_ARGS; i++)
                (*cur_svc)->args[(*cur_svc)->nargs++] = xstrdup(tok[i]);
        }
        return;
    }
    if (!strcmp(tok[0], "on") && n >= 2) {
        *cur_act = act_find_or_new(tok[1]);
        *cur_svc = NULL;
        return;
    }
    if (!strcmp(tok[0], "import") && n >= 2) {
        if (depth < 8) {
            char p[4096];
            box_path(tok[1], p, sizeof p);
            parse_file(p, depth + 1);
        }
        return;
    }

    if (indented && *cur_svc && strcmp(tok[0], "service") != 0 &&
        strcmp(tok[0], "on") != 0) {
        svc_add_option(*cur_svc, tok, n);
        return;
    }
    if (indented && *cur_act && (*cur_act)->ncmds < MAX_CMDS) {
        struct cmd *c = &(*cur_act)->cmds[(*cur_act)->ncmds++];
        c->name = xstrdup(tok[0]);
        for (int i = 1; i < n && c->nargs < 8; i++) c->args[c->nargs++] = xstrdup(tok[i]);
    }
}

static void parse_file(const char *path, int depth)
{
    FILE *f = fopen(path, "r");
    if (!f) return;
    char line[2048];
    struct service *cur_svc = NULL;
    struct action *cur_act = NULL;
    while (fgets(line, sizeof line, f)) {
        size_t L = strlen(line);
        if (L && line[L - 1] == '\n') line[L - 1] = 0;
        /* 续行 */
        while (L > 1 && line[L - 2] == '\\') {
            line[L - 2] = 0;
            if (!fgets(line + L - 2, (int)(sizeof line - (L - 2)), f)) break;
            L = strlen(line);
            if (L && line[L - 1] == '\n') line[L - 1] = 0;
        }
        parse_line(line, &cur_svc, &cur_act, depth);
    }
    fclose(f);
}

/* ---------------- 执行 init.rc 命令 ---------------- */

static void start_service(struct service *s, const char *reason);

static void setprop_box(const char *k, const char *v)
{
    /* 属性区是 bionic 的二进制布局，这里不直接改它；把写入意图记到盒子里，
     * propsetup 生成时已含默认值，guest 侧 getprop 走自己的逻辑。 */
    char p[4096];
    box_path("/dev/__properties__/andbox.props", p, sizeof p);
    FILE *f = fopen(p, "a");
    if (f) { fprintf(f, "%s=%s\n", k, v); fclose(f); }
}

static void run_cmd(struct cmd *c, int *exit_after)
{
    const char *n = c->name;
    if (!strcmp(n, "start") && c->nargs >= 1) {
        struct service *s = svc_find(c->args[0]);
        if (s) start_service(s, "start");
        else say("init: 未定义的服务 %s", c->args[0]);
    } else if (!strcmp(n, "class_start") && c->nargs >= 1) {
        for (int i = 0; i < g_nsvc; i++)
            if (g_svc[i].cls && !strcmp(g_svc[i].cls, c->args[0]) && !g_svc[i].disabled)
                start_service(&g_svc[i], "class_start");
    } else if (!strcmp(n, "class_stop") && c->nargs >= 1) {
        for (int i = 0; i < g_nsvc; i++)
            if (g_svc[i].cls && !strcmp(g_svc[i].cls, c->args[0]) && g_svc[i].pid > 0) {
                kill(g_svc[i].pid, SIGTERM);
                g_svc[i].pid = 0;
                g_svc[i].done = 1;
            }
    } else if (!strcmp(n, "mkdir") && c->nargs >= 1) {
        char p[4096];
        mode_t m = c->nargs >= 2 ? (mode_t)strtoul(c->args[1], NULL, 8) : 0755;
        box_path(c->args[0], p, sizeof p);
        mkdir_p(p, m);
        chmod(p, m);
    } else if (!strcmp(n, "chmod") && c->nargs >= 2) {
        char p[4096];
        box_path(c->args[0], p, sizeof p);
        chmod(p, (mode_t)strtoul(c->args[1], NULL, 8));
    } else if (!strcmp(n, "chown") && c->nargs >= 3) {
        /* 普通应用改不了属主，只记录 */
    } else if (!strcmp(n, "write") && c->nargs >= 2) {
        char p[4096], dir[4096];
        box_path(c->args[0], p, sizeof p);
        snprintf(dir, sizeof dir, "%s", p);
        char *slash = strrchr(dir, '/');
        if (slash) { *slash = 0; mkdir_p(dir, 0775); }
        FILE *f = fopen(p, "a");
        if (f) { fprintf(f, "%s\n", c->args[1]); fclose(f); }
    } else if (!strcmp(n, "setprop") && c->nargs >= 2) {
        setprop_box(c->args[0], c->nargs >= 2 ? c->args[1] : "");
    } else if (!strcmp(n, "export") && c->nargs >= 2) {
        setenv(c->args[0], c->args[1], 1);
    } else if (!strcmp(n, "symlink") && c->nargs >= 2) {
        char t[4096], l[4096];
        box_path(c->args[0], t, sizeof t);
        box_path(c->args[1], l, sizeof l);
        unlink(l);
        if (symlink(t, l) != 0) { /* 跨设备时退化成占位 */ }
    } else if (!strcmp(n, "exec") && c->nargs >= 1) {
        int i = 0;
        if (!strcmp(c->args[0], "--")) i = 1;
        char *argv[10];
        int k = 0;
        argv[k++] = "andbox-init-exec";
        for (; i < c->nargs && k < 9; i++) argv[k++] = c->args[i];
        if (!g_dry && g_andbox && k > 1) {
            char guest[4096];
            snprintf(guest, sizeof guest, "%s", argv[1]);
            char *v[12];
            int vn = 0;
            v[0] = g_andbox; v[1] = g_root; vn = 2;
            v[vn++] = guest;
            for (int j = 2; j < k; j++) v[vn++] = argv[j];
            v[vn] = NULL;
            pid_t p = fork();
            if (p == 0) { execv(g_andbox, v); _exit(127); }
            if (p > 0) waitpid(p, NULL, 0);
        }
    } else if (!strcmp(n, "wait")) {
        for (;;) { pid_t p = waitpid(-1, NULL, 0); if (p <= 0) break; }
    } else if (!strcmp(n, "trigger")) {
        if (c->nargs >= 1) {
            struct action *a = act_find_or_new(c->args[0]);
            if (a) { say("init: 触发 %s", c->args[0]); for (int i = 0; i < a->ncmds; i++) run_cmd(&a->cmds[i], exit_after); }
        }
    } else if (!strcmp(n, "stop") && c->nargs >= 1) {
        struct service *s = svc_find(c->args[0]);
        if (s && s->pid > 0) { kill(s->pid, SIGTERM); s->pid = 0; s->done = 1; }
    }
    /* setcon/restorecon/load_policy 之类在无 root 下无效，静默跳过 */
}

/* ---------------- 服务 ---------------- */

static int make_socket(const char *name, const char *type, char *out_path, size_t n)
{
    char dir[4096];
    box_path("/dev/socket", dir, sizeof dir);
    mkdir_p(dir, 0771);
    snprintf(out_path, n, "%s/%s", dir, name);
    unlink(out_path);

    int fd = -1;
    if (type && (!strcmp(type, "stream") || !strcmp(type, "dgram"))) {
        fd = socket(AF_UNIX, strcmp(type, "stream") ? SOCK_DGRAM : SOCK_STREAM, 0);
        if (fd < 0) return -1;
        struct sockaddr_un a;
        memset(&a, 0, sizeof a);
        a.sun_family = AF_UNIX;
        snprintf(a.sun_path, sizeof a.sun_path, "%s", out_path);
        if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return -1; }
        if (!strcmp(type, "stream") && listen(fd, 8) != 0) { close(fd); return -1; }
    }
    return fd;
}

static void start_service(struct service *s, const char *reason)
{
    if (s->pid > 0) return;
    if (s->done) return;
    if (g_dry) { say("init: [dry] 要拉起 %s (%s) 原因 %s", s->name, s->path, reason); return; }

    char guest_path[4096], probe[4096];
    snprintf(guest_path, sizeof guest_path, "%s", s->path);
    box_path(s->path, probe, sizeof probe);
    if (access(probe, X_OK) != 0) {
        say("init: %s 缺失（盒子内没有 %s），跳过", s->name, s->path);
        g_miss++;
        s->done = 1;
        return;
    }

    if (s->sock_name && s->sock_fd < 0) {
        char sp[4096];
        s->sock_fd = make_socket(s->sock_name, s->sock_type, sp, sizeof sp);
        if (s->sock_fd < 0) say("init: 服务 %s 的 socket %s 建不出来", s->name, s->sock_name);
        else say("init: socket %s 就绪", sp);
    }

    char *argv[16];
    int n = 0;
    if (g_andbox) { argv[n++] = g_andbox; argv[n++] = g_root; }
    argv[n++] = guest_path;
    for (int i = 0; i < s->nargs && n < 14; i++) argv[n++] = s->args[i];
    argv[n] = NULL;

    pid_t p = fork();
    if (p == 0) {
        /* 环境：bionic/ART 认这些 */
        setenv("ANDROID_ROOT", "/system", 1);
        setenv("ANDROID_DATA", "/data", 1);
        setenv("ANDROID_ART_ROOT", "/apex/com.android.art", 1);
        setenv("ANDROID_I18N_ROOT", "/apex/com.android.i18n", 1);
        setenv("ANDROID_TZDATA_ROOT", "/apex/com.android.tzdata", 1);
        setenv("ANDROID_RUNTIME_ROOT", "/apex/com.android.runtime", 1);
        setenv("TMPDIR", "/data/local/tmp", 1);
        setenv("PATH", "/system/bin:/system/xbin:/vendor/bin", 1);
        if (s->sock_name && s->sock_fd >= 0) {
            char k[128];
            snprintf(k, sizeof k, "ANDROID_SOCKET_%s", s->sock_name);
            char v[16];
            snprintf(v, sizeof v, "%d", s->sock_fd);
            setenv(k, v, 1);
        }
        for (int i = 0; i < s->nenv; i++) {
            char *eq = strchr(s->env[i], '=');
            if (eq) { *eq = 0; setenv(s->env[i], eq + 1, 1); *eq = '='; }
        }
        /* 预载 shim：属性 / SELinux / binder 对所有服务都要；
           共享内存与图形相关再加 libashmem（zygote、surfaceflinger 靠它拿 BufferQueue） */
        char sock[4096], preload[8192] = "";
        static const char *base_shims[] = {
            "/system/lib64/libseccompshim.so",
            "/system/lib64/libpropshim.so",
            "/system/lib64/libsepolshim.so",
            "/system/lib64/libbindershim.so",
        };
        for (size_t si = 0; si < sizeof(base_shims) / sizeof(base_shims[0]); si++) {
            char p[4096];
            box_path(base_shims[si], p, sizeof p);
            if (access(p, R_OK) != 0) continue;
            if (preload[0]) strncat(preload, ":", sizeof(preload) - strlen(preload) - 1);
            strncat(preload, p, sizeof(preload) - strlen(preload) - 1);
        }
        if (s->name && (strstr(s->name, "zygote") || strstr(s->name, "surfaceflinger") ||
                        strstr(s->name, "app_process") || strstr(s->name, "mediaserver") ||
                        strstr(s->name, "media") || strstr(s->name, "bootanim"))) {
            char p[4096];
            box_path("/system/lib64/libashmem.so", p, sizeof p);
            if (access(p, R_OK) == 0) {
                if (preload[0]) strncat(preload, ":", sizeof(preload) - strlen(preload) - 1);
                strncat(preload, p, sizeof(preload) - strlen(preload) - 1);
            }
        }
        box_path("/dev/socket/binder_relay", sock, sizeof sock);
        setenv("ANDBOX_BINDER", sock, 1);
        /* 路径改写：默认用 libpathshim 在用户态把 /system 等换到盒子根，
         * 不再给每个 guest 进程配一个 ptrace tracer。几百个进程时这是
         * 能不能扛住的分水岭。静态链接的程序不认 LD_PRELOAD，才回退 nexec。 */
        int use_trace = g_trace || s->need_trace;
        if (!use_trace) {
            char p[4096];
            box_path("/system/lib64/libpathshim.so", p, sizeof p);
            if (access(p, R_OK) == 0) {
                if (preload[0]) strncat(preload, ":", sizeof(preload) - strlen(preload) - 1);
                strncat(preload, p, sizeof(preload) - strlen(preload) - 1);
                setenv("ORTUI_ROOT", (char *)g_root, 1);
            } else {
                use_trace = 1;   /* 没有 pathshim 就只能靠 ptrace */
            }
        }
        if (preload[0]) setenv("LD_PRELOAD", preload, 1);
        if (!use_trace) {
            /* 不套 nexec：chdir 到盒根，直接把 guest 路径拼成宿主路径执行 */
            chdir(g_root);
            char host[4096];
            if (guest_path[0] == '/') snprintf(host, sizeof host, "%s%s", g_root, guest_path);
            else snprintf(host, sizeof host, "%s", guest_path);
            execv(host, argv);
            /* 盒子根常被挂成 noexec（app_data_file 只给读），execve 直接 EACCES。
             * 这时改为在内存里拼进程映像：mmap 段、重定位、跳 entry，
             * 绕开文件系统的 noexec。仍不行才报错退出。 */
            int e = errno;
            if (e == EACCES || e == ENOEXEC || e == EPERM) {
                extern int memexec(const char *, char *const *, char *const *);
                int rc = memexec(host, argv, environ);
                fprintf(stderr, "init: exec 被拒(errno=%d)，内存加载 %s 也失败: rc=%d\n",
                        e, host, rc);
            } else {
                fprintf(stderr, "init: exec %s 失败 errno=%d\n", host, e);
            }
            _exit(127);
        }
        /* 服务本身也要活在"假根"里：用盒根的 nexec 再包一层，
           否则服务进程看不到盒子里的 /system。 */
        char nexec[4096];
        box_path("/system/bin/nexec", nexec, sizeof nexec);
        if (access(nexec, X_OK) == 0) {
            char *wrap[64];
            int w = 0;
            wrap[w++] = nexec;
            wrap[w++] = "--root";
            wrap[w++] = (char *)g_root;
            wrap[w++] = "--cwd";
            wrap[w++] = (char *)g_root;
            wrap[w++] = "--fake";
            wrap[w++] = guest_path;
            for (int i = 1; i < n && w < 62; i++) wrap[w++] = argv[i];
            wrap[w] = NULL;
            execv(nexec, wrap);
        }
        execv(argv[0], argv);
        _exit(127);
    }
    if (p < 0) { say("init: fork %s 失败 %s", s->name, strerror(errno)); g_fail++; return; }

    s->pid = p;
    s->started = 1;
    s->start_time = time(NULL);
    g_running++;
    if (s->sock_fd >= 0) { close(s->sock_fd); s->sock_fd = -1; }  /* 子进程已继承 */
    say("init: 拉起 %s pid=%d（%s）", s->name, (int)p, reason);
}

static int g_kill_fast;      /* 起来不到 2 秒就被 SIGKILL 的次数 */
static int g_kill_warned;

/* 启动时把进程配额量出来：部分 ROM 把 RLIMIT_NPROC 压得很低，
 * 容器里 zygote fork 到一半就 EAGAIN，表现成"服务莫名启动不了"。 */
static void probe_process_quota(void)
{
    struct rlimit rl;
    if (getrlimit(RLIMIT_NPROC, &rl) != 0) return;
    unsigned long long soft = (unsigned long long)rl.rlim_cur;
    unsigned long long hard = (unsigned long long)rl.rlim_max;
    say("init: 进程配额 soft=%llu hard=%llu", soft, hard);
    if (rl.rlim_cur != RLIM_INFINITY && rl.rlim_cur < rl.rlim_max) {
        struct rlimit up = rl;
        up.rlim_cur = rl.rlim_max;
        if (setrlimit(RLIMIT_NPROC, &up) == 0)
            say("init: 进程配额已抬到 hard=%llu", hard);
        else
            say("init: 抬配额失败 errno=%d", errno);
    }
}

static void reap_and_supervise(void)
{
    time_t now = time(NULL);
    int st;
    pid_t p;
    while ((p = waitpid(-1, &st, WNOHANG)) > 0) {
        for (int i = 0; i < g_nsvc; i++) {
            struct service *s = &g_svc[i];
            if (s->pid != p) continue;
            s->pid = 0;
            if (g_running > 0) g_running--;
            int code = WIFEXITED(st) ? WEXITSTATUS(st) : -1;
            /* 被 SIGKILL 且活得极短：多半是 ROM 的进程数/后台限制在杀，
             * 而不是服务自己崩。攒够几次就给一条明确提示。 */
            if (WIFSIGNALED(st) && WTERMSIG(st) == SIGKILL) {
                time_t up = now - s->start_time;
                if (up <= 2 && ++g_kill_fast >= 5 && !g_kill_warned) {
                    g_kill_warned = 1;
                    say("init: 警告 连续 %d 次进程刚起就被 SIGKILL，"
                        "疑似系统在限制子进程/后台进程；请在开发者选项里把"
                        "「后台进程限制 / 子进程限制」设为无限制", g_kill_fast);
                }
            }
            if (s->oneshot) {
                s->done = 1;
                say("init: %s 结束（oneshot, code=%d）", s->name, code);
            } else if (g_stop) {
                s->done = 1;
            } else {
                s->failures++;
                /* 用 pathshim 起不来、又没被 SIGKILL：多半是静态链接不认
                 * LD_PRELOAD，第三次起改用 ptrace 兜底。 */
                if (!s->need_trace && !g_trace && s->failures == 3) {
                    s->need_trace = 1;
                    say("init: %s 连续 %d 次没起来，改用 ptrace 模式（疑似静态链接）",
                        s->name, s->failures);
                }
                int backoff = s->failures > 5 ? 30 : (1 << (s->failures > 4 ? 4 : s->failures));
                s->next_try = now + backoff;
                say("init: %s 退出 code=%d，%ds 后重启", s->name, code, backoff);
            }
        }
    }
    for (int i = 0; i < g_nsvc; i++) {
        struct service *s = &g_svc[i];
        if (s->pid > 0 || s->done || !s->started) continue;
        if (s->next_try && now < s->next_try) continue;
        if (g_jobs > 0 && g_running >= g_jobs) break;   /* 窗口满了，下一轮再来 */
        start_service(s, "restart");
    }
}

/* ---------------- 自动建服务表 ---------------- */

struct seed { const char *name, *path, *cls, *socket, *arg1, *arg2; };

static const struct seed g_seeds[] = {
    { "servicemanager",  "/system/bin/servicemanager",  "core", "servicemanager", NULL, NULL },
    { "hwservicemanager","/system/bin/hwservicemanager","core", "hwservicemanager", NULL, NULL },
    { "vndservicemanager","/system/bin/vndservicemanager","core", NULL, NULL, NULL },
    { "apexd",           "/system/bin/apexd",           "core", NULL, NULL, NULL },
    { "logd",            "/system/bin/logd",            "core", NULL, NULL, NULL },
    { "surfaceflinger",  "/system/bin/surfaceflinger",  "core", "surfaceflinger", NULL, NULL },
    { "netd",            "/system/bin/netd",            "main", "netd", NULL, NULL },
    { "installd",        "/system/bin/installd",        "main", "installd", NULL, NULL },
    { "zygote",          "/system/bin/app_process64",   "main", "zygote",
      "/system/bin", "--zygote" },
    { "media",           "/system/bin/mediaserver",     "main", NULL, NULL, NULL },
    { "audioserver",     "/system/bin/audioserver",     "main", NULL, NULL, NULL },
    { "cameraserver",    "/system/bin/cameraserver",    "main", NULL, NULL, NULL },
};

static void autodetect(void)
{
    for (size_t i = 0; i < sizeof g_seeds / sizeof *g_seeds; i++) {
        char p[4096];
        box_path(g_seeds[i].path, p, sizeof p);
        if (access(p, X_OK) != 0) continue;
        struct service *s = svc_new(g_seeds[i].name, g_seeds[i].path);
        if (!s) break;
        s->cls = xstrdup(g_seeds[i].cls);
        if (g_seeds[i].socket) {
            s->sock_name = xstrdup(g_seeds[i].socket);
            s->sock_type = xstrdup("stream");
        }
        if (g_seeds[i].arg1 && s->nargs < MAX_ARGS) s->args[s->nargs++] = xstrdup(g_seeds[i].arg1);
        if (g_seeds[i].arg2 && s->nargs < MAX_ARGS) s->args[s->nargs++] = xstrdup(g_seeds[i].arg2);
        say("init: 自动识别到 %s", g_seeds[i].path);
    }
    /* 有 zygote 就顺手把 system_server 拉起来 */
    struct service *z = svc_find("zygote");
    if (z && z->nargs < MAX_ARGS) z->args[z->nargs++] = xstrdup("--start-system-server");

    struct action *boot = act_find_or_new("boot");
    if (!boot) return;
    const char *seq[][2] = {
        { "class_start", "core" }, { "class_start", "main" },
        { "class_start", "late_start" }, { "start", "zygote" },
    };
    for (int i = 0; i < 4; i++) {
        struct cmd *c = &boot->cmds[boot->ncmds++];
        c->name = xstrdup(seq[i][0]);
        c->args[0] = xstrdup(seq[i][1]);
        c->nargs = 1;
    }
}

/* ---------------- 准备 ---------------- */

static void prepare_box(void)
{
    const char *dirs[] = {
        "/dev", "/dev/socket", "/dev/graphics", "/dev/__properties__",
        "/dev/binderfs", "/dev/ashmem", "/data/local/tmp", "/data/system",
        "/system/bin", "/system/lib64", "/system/etc", "/proc", "/sys", "/mnt",
        "/tmp", "/storage/emulated/0"
    };
    for (size_t i = 0; i < sizeof dirs / sizeof *dirs; i++) {
        char p[4096];
        box_path(dirs[i], p, sizeof p);
        mkdir_p(p, 0775);
    }
    /* 设备节点：普通应用建不了真的字符设备，建占位文件让 open 成功；
     * 真正的语义由 binder shim / ashmem shim / sf 代理在用户态补齐。 */
    const char *nodes[] = { "/dev/binder", "/dev/hwbinder", "/dev/vndbinder",
                            "/dev/ashmem", "/dev/null", "/dev/zero", "/dev/random",
                            "/dev/urandom", "/dev/kmsg", "/dev/console" };
    for (size_t i = 0; i < sizeof nodes / sizeof *nodes; i++) {
        char p[4096];
        box_path(nodes[i], p, sizeof p);
        mkdir_p(p, 0666);
        int fd = open(p, O_RDWR | O_CREAT, 0666);
        if (fd >= 0) close(fd);
    }
}

static void write_boot_id(void)
{
    char p[4096];
    box_path("/dev/.andbox.boot", p, sizeof p);
    FILE *f = fopen(p, "w");
    if (!f) return;
    fprintf(f, "andbox-init\nservices=%d\nactions=%d\n", g_nsvc, g_nact);
    fclose(f);
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "用法: %s <盒子根> [--dry] [--report <文件>] [--andbox <路径>]\n", argv[0]);
        return 2;
    }
    g_root = argv[1];
    g_andbox = getenv("ANDBOX_BIN");
    char *rc_path = NULL;

    for (int i = 2; i < argc; i++) {
        if (!strcmp(argv[i], "--dry")) g_dry = 1;
        else if (!strcmp(argv[i], "--report") && i + 1 < argc) {
            g_report = fopen(argv[++i], "w");
        } else if (!strcmp(argv[i], "--andbox") && i + 1 < argc) {
            g_andbox = argv[++i];
        } else if (!strcmp(argv[i], "--rc") && i + 1 < argc) {
            rc_path = argv[++i];
        } else if (!strcmp(argv[i], "--trace")) {
            g_trace = 1;
        } else if (!strcmp(argv[i], "--jobs") && i + 1 < argc) {
            g_jobs = atoi(argv[++i]);
        }
    }

    signal(SIGCHLD, SIG_DFL);
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);

    prepare_box();

    char candidate[4096];
    if (rc_path) {
        snprintf(candidate, sizeof candidate, "%s", rc_path);
    } else {
        const char *cands[] = {
            "/system/etc/init/hw/init.rc", "/system/etc/init/init.rc",
            "/init.rc", "/init.environ.rc"
        };
        candidate[0] = 0;
        for (size_t i = 0; i < sizeof cands / sizeof *cands; i++) {
            char p[4096];
            box_path(cands[i], p, sizeof p);
            if (access(p, R_OK) == 0) { snprintf(candidate, sizeof candidate, "%s", p); break; }
        }
    }
    if (!candidate[0]) {
        say("init: 盒子里没有 init.rc，按已知可执行文件自动建服务表");
        autodetect();
        if (g_nsvc == 0) {
            say("init: 盒子里没有可启动的系统服务（system/bin 空）");
            return 3;
        }
        goto run_actions;
    }
    say("init: 解析 %s", candidate);
    parse_file(candidate, 0);
    say("init: 服务 %d 个，动作 %d 个", g_nsvc, g_nact);
run_actions:;

    /* 按 Android 的顺序跑一轮：early-init → init → late-init → boot → post-fs-data */
    const char *order[] = { "early-init", "init", "charger", "late-init", "boot", "post-fs-data" };
    for (size_t i = 0; i < sizeof order / sizeof *order; i++) {
        for (int j = 0; j < g_nact; j++) {
            if (strcmp(g_act[j].trigger, order[i]) != 0) continue;
            for (int k = 0; k < g_act[j].ncmds; k++) {
                int dummy = 0;
                run_cmd(&g_act[j].cmds[k], &dummy);
                reap_and_supervise();
            }
        }
    }

    probe_process_quota();
    write_boot_id();

    int alive = 0, expect = 0;
    for (int i = 0; i < g_nsvc; i++) {
        if (g_svc[i].started) alive++;
        if (g_svc[i].started && !g_svc[i].oneshot) expect++;
    }
    say("init: 首轮拉起 %d 个服务（常驻 %d）", alive, expect);
    say("init: 服务汇总 启动=%d 缺失=%d 失败=%d 总=%d", alive, g_miss, g_fail, g_nsvc);
    {
        char miss_list[512] = "";
        int listed = 0;
        for (int i = 0; i < g_nsvc && listed < 8; i++) {
            if (!g_svc[i].started) {
                strncat(miss_list, g_svc[i].name, sizeof(miss_list) - strlen(miss_list) - 1);
                strncat(miss_list, " ", sizeof(miss_list) - strlen(miss_list) - 1);
                listed++;
            }
        }
        if (miss_list[0]) say("init: 未启动的服务：%s", miss_list);
    }

    /* 监督循环：按 Android 默认，服务退出就重启，直到外部喊停 */
    alarm(0);
    int idle_rounds = 0;
    while (!g_stop) {
        reap_and_supervise();
        int running = 0, pending = 0;
        for (int i = 0; i < g_nsvc; i++) {
            if (g_svc[i].pid > 0) running++;
            if (g_svc[i].started && !g_svc[i].done && g_svc[i].pid == 0) pending++;
        }
        if (running == 0 && pending == 0) {
            if (++idle_rounds >= 4) break;   /* 2s 内没东西可跑就收工 */
        } else {
            idle_rounds = 0;
        }
        struct timespec ts = { 0, 500 * 1000 * 1000 };
        nanosleep(&ts, NULL);
    }

    if (g_stop) {
        for (int i = 0; i < g_nsvc; i++)
            if (g_svc[i].pid > 0) kill(g_svc[i].pid, SIGTERM);
        for (int i = 0; i < 20; i++) { if (waitpid(-1, NULL, WNOHANG) <= 0) break; usleep(50000); }
        say("init: 已停止全部服务");
    }

    if (g_report) fclose(g_report);
    return alive > 0 ? 0 : 4;
}