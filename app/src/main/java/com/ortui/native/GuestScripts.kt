// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.native

/**
 * 装进客机的三个小脚本。
 *
 * 之所以写在常量里而不是 assets：它们是纯文本，改一行就要重新打包 assets 反而更麻烦；
 * 而且写文件时顺手 chmod +x，省得 PRoot 里因为权限位不对跑不起来。
 *
 * 脚本里的 `§` 是 `$` 的占位符——Kotlin 原始字符串里写 `$` 要转义，满屏 `${'$'}` 会把
 * shell 代码读废。生成时统一替换回来。
 */
object GuestScripts {

    private fun unescape(text: String) = text.replace('§', '$')

    /** 桌面：Xvfb 起 X 服务器，x11vnc 把画面交给自研客户端，窗口管理器让客机像台电脑。 */
    val desktop: String get() = unescape(
        """
        #!/bin/sh
        # YouGuest 图形桌面。画面由手机上的自研 RFB 客户端显示（127.0.0.1:5900）。
        CONF=/etc/yg-desktop.conf
        DISP=§{YG_DISPLAY:-:0}
        PORT=§{YG_RFB_PORT:-5900}
        log() { echo "[yg-desktop] §*"; }

        load_conf() { [ -f §CONF ] && . §CONF; }

        cmd_install() {
          p=§{1:-light}
          load_conf
          log "更新软件源…（国内走清华镜像）"
          apk update >/dev/null 2>&1 || apk update || true

          # Xvfb 的包名在不同 Alpine 版本里不一样，先查再装。
          xpkg=$(apk search -q -x xorg-server-xvfb 2>/dev/null | head -1)
          [ -n "§xpkg" ] || xpkg=$(apk search -q xvfb 2>/dev/null | head -1)
          [ -n "§xpkg" ] || xpkg=xorg-server-xvfb
          log "装 X 服务器（§xpkg）、x11vnc、终端…"
          apk add -q --no-cache curl xterm xdotool "§xpkg" x11vnc >/tmp/yg-apk.log 2>&1
          tail -3 /tmp/yg-apk.log
          if ! command -v x11vnc >/dev/null 2>&1; then
            log "x11vnc 没装上，先确认网络能到镜像站：apk update 看输出"
            exit 1
          fi
          apk add -q --no-cache xkeyboard-config 2>/dev/null || true

          if [ "§p" = "full" ]; then
            log "装 Xfce4（约 300 MB，慢一点）…"
            apk add -q --no-cache xfce4 xfce4-terminal thunar mousepad dbus 2>&1 | tail -3 || true
            command -v xfce4-session >/dev/null 2>&1 && wm=xfce4-session
          fi
          if [ -z "§wm" ]; then
            log "装轻量桌面…"
            apk add -q --no-cache icewm pcmanfm dbus 2>&1 | tail -2 || true
            command -v icewm-session >/dev/null 2>&1 && wm=icewm-session
          fi
          if [ -z "§wm" ]; then
            apk add -q --no-cache fluxbox 2>/dev/null || true
            command -v startfluxbox >/dev/null 2>&1 && wm=startfluxbox
          fi
          if [ -z "§wm" ]; then
            apk add -q --no-cache jwm 2>/dev/null || true
            command -v jwm >/dev/null 2>&1 && wm=jwm
          fi
          [ -n "§wm" ] || { log "没有可用的窗口管理器，只有 xterm 也能用：wm 留空"; wm=""; }

          log "装字体（含中日韩）…"
          apk add -q --no-cache ttf-dejavu 2>/dev/null || true
          apk add -q --no-cache font-noto 2>/dev/null || true
          cjk=$(apk search -q 'noto*cjk' 2>/dev/null | head -1)
          [ -n "§cjk" ] && apk add -q --no-cache "§cjk" 2>/dev/null || true
          cjk2=$(apk search -q 'wqy*' 2>/dev/null | head -1)
          [ -n "§cjk2" ] && apk add -q --no-cache "§cjk2" 2>/dev/null || true
          fc-cache -f >/dev/null 2>&1 || true

          printf 'YG_PROFILE=§p\nYG_WM=§wm\n' > §CONF
          log "装好了：§p（§{wm:-无窗口管理器}）"
        }

        start_x() {
          if ! pgrep -f "Xvfb §DISP" >/dev/null 2>&1; then
            log "启动 Xvfb §DISP §GEOM"
            nohup Xvfb §DISP -screen 0 "§GEOMx24" -nolisten tcp -ac >/var/log/yg-xvfb.log 2>&1 &
            i=0
            while [ §i -lt 20 ]; do
              [ -S "/tmp/.X11-unix/X§{DISP#:}" ] && break
              sleep 0.5; i=§((i+1))
            done
          fi
          if ! pgrep -f "x11vnc .*-rfbport §PORT" >/dev/null 2>&1; then
            log "启动 x11vnc :§PORT（只发 copyrect/hextile/raw，客户端也只实现这些）"
            nohup x11vnc -display §DISP -rfbport §PORT -nopw -forever -shared \
              -encodings copyrect,hextile,raw -noxdamage -noremoteedb -norc -quiet \
              >/var/log/yg-x11vnc.log 2>&1 &
            sleep 2
          fi
        }

        start_wm() {
          load_conf
          [ -n "§YG_WM" ] || { log "没有窗口管理器，直接给一个 xterm"; 
            pgrep -f "xterm" >/dev/null 2>&1 || { export DISPLAY=§DISP; nohup xterm >/var/log/yg-xterm.log 2>&1 & sleep 1; }
            return 0; }
          pgrep -f "§YG_WM" >/dev/null 2>&1 && return 0
          log "启动窗口管理器 §YG_WM"
          export DISPLAY=§DISP
          if command -v dbus-run-session >/dev/null 2>&1; then
            nohup dbus-run-session -- §YG_WM >/var/log/yg-wm.log 2>&1 &
          else
            nohup §YG_WM >/var/log/yg-wm.log 2>&1 &
          fi
          sleep 3
        }

        cmd_start() {
          GEOM=§{1:-1280x720}
          load_conf
          start_x
          start_wm
          if pgrep -f "x11vnc .*-rfbport §PORT" >/dev/null 2>&1; then
            log "桌面就绪：§DISP §GEOM，客户端连 127.0.0.1:§PORT"
            exit 0
          fi
          log "x11vnc 没起来，最后几行日志："
          tail -5 /var/log/yg-x11vnc.log 2>/dev/null
          exit 1
        }

        cmd_stop() {
          pkill -f "x11vnc .*-rfbport §PORT" 2>/dev/null || true
          load_conf
          [ -n "§YG_WM" ] && pkill -f "§YG_WM" 2>/dev/null || true
          pkill -f "Xvfb §DISP" 2>/dev/null || true
          log "已停止"
        }

        cmd_status() {
          pgrep -a Xvfb 2>/dev/null || echo "Xvfb: 未运行"
          pgrep -a x11vnc 2>/dev/null || echo "x11vnc: 未运行"
          load_conf
          [ -n "§YG_WM" ] && { pgrep -a -f "§YG_WM" || echo "§YG_WM: 未运行"; }
          echo "配置：§(cat §CONF 2>/dev/null | tr '\n' ' ')"
        }

        case "§1" in
          install) shift; cmd_install "§@" ;;
          start)   shift; cmd_start "§@" ;;
          stop)    cmd_stop ;;
          status)  cmd_status ;;
          *) echo "用法: yg-desktop install [light|full] | start [1280x720] | stop | status" ;;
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
          apk add -q --no-cache curl >/dev/null 2>&1
        }
        get() { need_curl; curl -fsS "§BASE/v1/§1?token=§TOKEN"; echo; }
        post() { need_curl; curl -fsS -X POST --data-binary "§2" "§BASE/v1/§1?token=§TOKEN"; echo; }

        case "§1" in
          ""|help|-h|--help)
            cat <<'EOF'
        yg —— 直接在客机里读手机

          yg host | battery | network | sensors | location | permissions | apps | wifi
          yg clip              读手机剪贴板
          yg clip 文本         写进手机剪贴板
          yg notify 标题 内容  往手机通知栏推一条
          yg toast 文本        手机上弹一条提示
          yg vibrate [毫秒]    手机震动
          yg open 网址         用手机上的浏览器打开
          yg volume            读媒体音量
          yg volume 40         设媒体音量
          yg ls [inbox|outbox] 看互传目录
          yg get inbox/a.txt   从手机取文件（输出到标准输出）
          yg put a.txt inbox/  把文件放进手机
          yg url               当前桥地址（带 token）
        EOF
            ;;
          url) echo "§BASE/v1/<接口>?token=§TOKEN" ;;
          host|battery|network|sensors|location|permissions|apps|wifi) get "§1" ;;
          clip)
            if [ -n "§2" ]; then post clipboard "§2"; else get clipboard; fi ;;
          notify)
            need_curl
            curl -fsS -X POST -H 'Content-Type: application/json' \
              --data "{\"title\":\"§{2:-来自客机}\",\"text\":\"§{3:-}\"}" \
              "§BASE/v1/notify?token=§TOKEN"; echo ;;
          toast) post toast "§{2:-}";;
          vibrate) post vibrate "§{2:-120}";;
          volume)
            if [ -n "§2" ]; then post volume "§2"; else get volume; fi ;;
          open)
            need_curl
            curl -fsS "§BASE/v1/open?url=§2&token=§TOKEN"; echo ;;
          ls)
            need_curl
            curl -fsS "§BASE/v1/files?path=§{2:-inbox}&token=§TOKEN"; echo ;;
          get)
            need_curl
            curl -fsS "§BASE/v1/file?path=§{2:?用法: yg get inbox/a.txt}&token=§TOKEN" ;;
          put)
            need_curl
            src=§{2:?用法: yg put a.txt inbox/}
            dst=§{3:-inbox/§(basename "§src")}
            curl -fsS -T "§src" "§BASE/v1/file?path=§dst&token=§TOKEN"; echo ;;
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
