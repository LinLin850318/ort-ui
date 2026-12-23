// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

/**
 * 装进客机的两个小工具。
 *
 * 之所以写在常量里而不是 assets：它们是纯文本，改一行就要重新打包 assets 反而更麻烦；
 * 而且写文件时顺手 chmod +x，省得 PRoot 里因为权限位不对跑不起来。
 *
 * 脚本里的 `§` 是 `$` 的占位符——Kotlin 原始字符串里写 `$` 要转义，满屏 `${'$'}` 会把
 * shell 代码读废。生成时统一替换回来。
 */
object GuestScripts {

    private fun unescape(text: String) = text.replace('§', '$')

    /**
     * 桌面：Xvfb 起 X 服务器，x11vnc 把画面交给手机上的自研客户端，窗口管理器让客机像台电脑。
     *
     * 几个必须踩对的点（都是真机上报错过的地方）：
     * - `/var/log` 在 minirootfs 里不存在，重定向到它会让整条 nohup 命令直接失败；
     * - `/tmp/.X11-unix` 必须是 1777，否则 Xvfb 建不了套接字；
     * - 残留的 `/tmp/.X0-lock` 会让 Xvfb 以为已经有服务器在跑，直接退出；
     * - Xvfb 要加 `-noreset`，最后一个客户端退出时不能把整个屏幕重置掉；
     * - x11vnc 必须 `-noxdamage -noxrecord -noxfixes`：容器里这些扩展经常是残的。
     */
    val desktop: String get() = unescape(
        """
        #!/bin/sh
        # YouGuest 图形桌面。画面由手机上的自研 RFB 客户端显示（127.0.0.1:5900）。
        CONF=/etc/yg-desktop.conf
        DISP=§{YG_DISPLAY:-:0}
        PORT=§{YG_RFB_PORT:-5900}
        LOG=/var/log
        log() { echo "[yg-desktop] §*"; }

        prelude() {
          mkdir -p "§LOG" /tmp/.X11-unix /tmp/.xdg 2>/dev/null
          chmod 1777 /tmp/.X11-unix 2>/dev/null
          chmod 777 /tmp 2>/dev/null
        }

        load_conf() { [ -f "§CONF" ] && . "§CONF"; return 0; }

        # 依次换镜像试，第一个能 apk update 的就留着。
        pick_mirror() {
          ver=§(sed -n 's#.*/alpine/v\([0-9][0-9.]*\)/.*#\1#p' /etc/apk/repositories 2>/dev/null | head -1)
          [ -n "§ver" ] || ver=v3.20
          for m in \
            https://mirrors.tuna.tsinghua.edu.cn/alpine \
            https://mirrors.aliyun.com/alpine \
            https://mirrors.ustc.edu.cn/alpine \
            https://dl-cdn.alpinelinux.org/alpine
          do
            printf '%s\n%s\n' "§m/§ver/main" "§m/§ver/community" > /etc/apk/repositories
            if apk update >/tmp/yg-apk-update.log 2>&1; then
              log "软件源：§m"
              return 0
            fi
            log "换源：§m 不通"
          done
          log "所有镜像都不通，检查网络：yg network"
          return 1
        }

        cmd_install() {
          p=§{1:-light}
          load_conf
          prelude
          log "安装桌面（§p），先更新索引…"
          pick_mirror || exit 2

          # 包名是对着 Alpine v3.20 aarch64 的真实索引核过的：
          #   Xvfb 的包叫 xvfb（属于 xorg-server 源），不在 main 里而在 community。
          if apk search -q -x xvfb >/dev/null 2>&1; then
            xpkg=xvfb
          elif apk search -q -x xorg-server-xvfb >/dev/null 2>&1; then
            xpkg=xorg-server-xvfb
          else
            xpkg=xvfb
          fi
          log "装 X 服务器（§xpkg）、x11vnc、xterm…"
          apk add -q --no-cache curl xterm xdotool xkeyboard-config xsetroot "§xpkg" x11vnc >/tmp/yg-apk.log 2>&1
          tail -3 /tmp/yg-apk.log
          if ! command -v x11vnc >/dev/null 2>&1; then
            log "x11vnc 没装上。看 /tmp/yg-apk.log，或 yg network 确认能出网。"
            exit 3
          fi
          if ! command -v Xvfb >/dev/null 2>&1; then
            log "Xvfb 没装上（§xpkg 装完没有 Xvfb 可执行文件），apk search xvfb 看看。"
            exit 3
          fi

          wm=""
          if [ "§p" = "full" ]; then
            log "装 Xfce4（约 300 MB，慢一点）…"
            apk add -q --no-cache xfce4 xfce4-terminal thunar mousepad dbus >/tmp/yg-apk-full.log 2>&1 || tail -3 /tmp/yg-apk-full.log
            command -v xfce4-session >/dev/null 2>&1 && wm=xfce4-session
          fi
          if [ -z "§wm" ]; then
            log "装轻量桌面 IceWM…"
            apk add -q --no-cache icewm pcmanfm dbus >/tmp/yg-apk-light.log 2>&1 || tail -2 /tmp/yg-apk-light.log
            command -v icewm-session >/dev/null 2>&1 && wm=icewm-session
            [ -n "§wm" ] || { command -v icewm >/dev/null 2>&1 && wm=icewm; }
          fi
          if [ -z "§wm" ]; then
            apk add -q --no-cache fluxbox 2>/dev/null || true
            command -v startfluxbox >/dev/null 2>&1 && wm=startfluxbox
          fi
          if [ -z "§wm" ]; then
            apk add -q --no-cache jwm 2>/dev/null || true
            command -v jwm >/dev/null 2>&1 && wm=jwm
          fi
          [ -n "§wm" ] || log "没有可用的窗口管理器，只留 xterm 也能用"

          # 字体：DejaVu 5 MB 保底；中文按体量选——轻量用文泉驿（9 MB），全套才装 Noto CJK（75 MB）。
          log "装字体…"
          apk add -q --no-cache font-dejavu 2>/dev/null || true
          if [ "§p" = "full" ]; then
            apk add -q --no-cache font-noto-cjk 2>/dev/null || apk add -q --no-cache font-wqy-zenhei 2>/dev/null || true
          else
            apk add -q --no-cache font-wqy-zenhei 2>/dev/null || apk add -q --no-cache font-noto-cjk 2>/dev/null || true
          fi
          fc-cache -f >/dev/null 2>&1 || true

          printf 'YG_PROFILE=§p\nYG_WM=§wm\nYG_GEOM=§{YG_GEOM:-1280x720}\n' > "§CONF"
          log "装好了：§p（§{wm:-无窗口管理器}）。以后点「桌面」就是秒开。"
        }

        start_x() {
          prelude
          if pgrep -f "Xvfb §DISP " >/dev/null 2>&1; then
            log "Xvfb 已在跑 §DISP"
            return 0
          fi
          rm -f "/tmp/.X§{DISP#:}-lock" "/tmp/.X11-unix/X§{DISP#:}" 2>/dev/null
          log "启动 Xvfb §DISP §{GEOM}x24"
          nohup Xvfb "§DISP" -screen 0 "§{GEOM}x24" -ac -nolisten tcp -noreset -dpi 96 \
            >"§LOG/yg-xvfb.log" 2>&1 &
          i=0
          while [ "§i" -lt 40 ]; do
            [ -S "/tmp/.X11-unix/X§{DISP#:}" ] && return 0
            sleep 0.25
            i=§((i+1))
          done
          log "Xvfb 没起来，日志："
          tail -6 "§LOG/yg-xvfb.log" 2>/dev/null
          return 1
        }

        start_vnc() {
          if pgrep -f "x11vnc .*-rfbport §PORT " >/dev/null 2>&1; then
            log "x11vnc 已在跑 :§PORT"
            return 0
          fi
          log "启动 x11vnc :§PORT（copyrect/hextile/raw）"
          nohup x11vnc -display "§DISP" -rfbport "§PORT" -nopw -forever -shared \
            -noxdamage -noxrecord -noxfixes -norc -noremoteedb \
            -wait 20 -defer 20 -repeat -encodings copyrect,hextile,raw \
            >"§LOG/yg-x11vnc.log" 2>&1 &
          i=0
          while [ "§i" -lt 40 ]; do
            grep -q "PORT=§PORT" "§LOG/yg-x11vnc.log" 2>/dev/null && return 0
            sleep 0.25
            i=§((i+1))
          done
          pgrep -f "x11vnc .*-rfbport §PORT " >/dev/null 2>&1 && return 0
          log "x11vnc 没起来，日志："
          tail -8 "§LOG/yg-x11vnc.log" 2>/dev/null
          return 1
        }

        start_wm() {
          load_conf
          export DISPLAY="§DISP"
          if [ -z "§YG_WM" ]; then
            log "没有窗口管理器，给一个 xterm"
            pgrep -f "xterm" >/dev/null 2>&1 || {
              nohup xterm >"§LOG/yg-xterm.log" 2>&1 &
              sleep 1
            }
            return 0
          fi
          pgrep -f "§YG_WM" >/dev/null 2>&1 && return 0
          log "启动窗口管理器 §YG_WM"
          if command -v dbus-run-session >/dev/null 2>&1; then
            nohup dbus-run-session -- "§YG_WM" >"§LOG/yg-wm.log" 2>&1 &
          else
            nohup "§YG_WM" >"§LOG/yg-wm.log" 2>&1 &
          fi
          sleep 2
        }

        cmd_start() {
          GEOM=§{1:-}
          load_conf
          [ -n "§GEOM" ] || GEOM=§{YG_GEOM:-1280x720}
          prelude
          start_x || exit 1
          start_vnc || exit 1
          start_wm
          log "桌面就绪：§DISP §GEOM · 客户端连 127.0.0.1:§PORT"
          exit 0
        }

        cmd_stop() {
          pkill -f "x11vnc .*-rfbport §PORT " 2>/dev/null || true
          load_conf
          [ -n "§YG_WM" ] && pkill -f "§YG_WM" 2>/dev/null || true
          pkill -f "xterm" 2>/dev/null || true
          pkill -f "Xvfb §DISP " 2>/dev/null || true
          rm -f "/tmp/.X§{DISP#:}-lock" 2>/dev/null
          log "已停止"
        }

        cmd_status() {
          load_conf
          echo "配置：§{YG_PROFILE:-未安装} · §{YG_WM:-无 WM} · §{YG_GEOM:-默认}"
          pgrep -a -f "Xvfb §DISP " 2>/dev/null || echo "Xvfb：未运行"
          pgrep -a -f "x11vnc" 2>/dev/null || echo "x11vnc：未运行"
          [ -S "/tmp/.X11-unix/X§{DISP#:}" ] && echo "X 套接字：在" || echo "X 套接字：不在"
          [ -f "§LOG/yg-x11vnc.log" ] && { echo "--- x11vnc 日志尾 ---"; tail -5 "§LOG/yg-x11vnc.log"; }
          [ -f "§LOG/yg-xvfb.log" ] && { echo "--- Xvfb 日志尾 ---"; tail -5 "§LOG/yg-xvfb.log"; }
        }

        cmd_logs() { tail -n "§{1:-20}" "§LOG/yg-x11vnc.log" 2>/dev/null; tail -n "§{1:-20}" "§LOG/yg-xvfb.log" 2>/dev/null; }

        case "§1" in
          install) shift; cmd_install "§@" ;;
          start)   shift; cmd_start "§@" ;;
          stop)    cmd_stop ;;
          status)  cmd_status ;;
          logs)    shift; cmd_logs "§@" ;;
          *) echo "用法: yg-desktop install [light|full] | start [1280x720] | stop | status | logs [行数]" ;;
        esac
        """.trimIndent()
    )

    /** 客机里的 `yg`：一行命令直接读手机的电量、位置、剪贴板，或往手机发通知。 */
    val cli: String get() = unescape(
        """
        #!/bin/sh
        # yg —— 在客机里直接调手机（宿主桥）的能力
        ENVFILE=/etc/youguest.env
        [ -f "§ENVFILE" ] && . "§ENVFILE"
        BASE=§{YG_URL:-http://127.0.0.1:7801}
        TOKEN=§{YG_TOKEN:-}

        need_curl() {
          command -v curl >/dev/null 2>&1 && return 0
          echo "首次使用，先装 curl…" >&2
          apk add -q --no-cache curl >/dev/null 2>&1 || { echo "装不上 curl，检查网络" >&2; exit 3; }
        }

        # JSON 字符串转义：内容里有引号也能发出去。
        esc() { printf '%s' "§1" | sed 's/\\\\/\\\\\\\\/g; s/"/\\\\"/g' | tr -d '\n'; }

        get() { need_curl; curl -fsS --max-time 8 "§BASE/v1/§1?token=§TOKEN"; echo; }
        post() { need_curl; curl -fsS --max-time 8 -X POST --data-binary "§2" "§BASE/v1/§1?token=§TOKEN"; echo; }
        json() { need_curl; curl -fsS --max-time 8 -X POST -H 'Content-Type: application/json' --data "§1" "§BASE/v1/§2?token=§TOKEN"; echo; }

        case "§1" in
          ""|help|-h|--help)
            cat <<'EOF'
        yg —— 直接在客机里读手机

          yg ping               先测桥通不通
          yg host | battery | network | sensors | location | permissions | apps | wifi
          yg clip               读手机剪贴板
          yg clip 文本          写进手机剪贴板
          yg notify 标题 内容   往手机通知栏推一条
          yg toast 文本         手机上弹一条提示
          yg vibrate [毫秒]     手机震动
          yg open 网址          用手机上的浏览器打开
          yg volume             读媒体音量
          yg volume 40          设媒体音量
          yg ls [inbox|outbox]  看互传目录
          yg get inbox/a.txt    从手机取文件（输出到标准输出）
          yg put a.txt inbox/   把文件放进手机
          yg url                当前桥地址（带 token）
        EOF
            ;;
          ping)
            need_curl
            if curl -fsS --max-time 3 "§BASE/v1/health?token=§TOKEN" >/dev/null 2>&1; then
              echo "桥通了：§BASE"
            else
              echo "桥不通：§BASE（手机上多看两眼「宿主」页）" >&2; exit 1
            fi ;;
          url) echo "§BASE/v1/<接口>?token=§TOKEN" ;;
          host|battery|network|sensors|location|permissions|apps|wifi) get "§1" ;;
          clip)
            if [ -n "§2" ]; then post clipboard "§2"; else get clipboard; fi ;;
          notify)
            _t=§(esc "§{2:-来自客机}")
            _b=§(esc "§{3:-}")
            json "{\"title\":\"§_t\",\"text\":\"§_b\"}" notify ;;
          toast) post toast "§{2:-}";;
          vibrate) post vibrate "§{2:-120}";;
          volume)
            if [ -n "§2" ]; then post volume "§2"; else get volume; fi ;;
          open)
            need_curl
            curl -fsS --max-time 8 "§BASE/v1/open?url=§2&token=§TOKEN"; echo ;;
          ls)
            need_curl
            curl -fsS --max-time 8 "§BASE/v1/files?path=§{2:-inbox}&token=§TOKEN"; echo ;;
          get)
            need_curl
            curl -fsS --max-time 30 "§BASE/v1/file?path=§{2:?用法: yg get inbox/a.txt}&token=§TOKEN" ;;
          put)
            need_curl
            src=§{2:?用法: yg put a.txt inbox/}
            dst=§{3:-inbox/§(basename "§src")}
            curl -fsS --max-time 60 -T "§src" "§BASE/v1/file?path=§dst&token=§TOKEN"; echo ;;
          *) echo "不认识的命令：§1（yg help 看用法）" >&2; exit 2 ;;
        esac
        """.trimIndent()
    )

    /** 桥启动时把地址和 token 落进客机，`yg` 与 curl 都能直接用。 */
    fun bridgeEnv(url: String, token: String): String =
        "# 由 YouGuest 写入，桥每次启动会更新\n" +
            "YG_URL=$url\n" +
            "YG_TOKEN=$token\n"
}
