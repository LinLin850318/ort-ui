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
     * 桌面：X 服务器把画面做出来，VNC 服务把画面交给手机上的自研客户端，窗口管理器让客机像台电脑。
     *
     * 显示有两条路线，脚本在装的时候自己选：
     * - Xvfb + x11vnc（老路线）：包最全的发行版走这条，x11vnc 只抓屏，不动 X 的东西；
     * - Xvnc（TigerVNC standalone）：X 服务器与 VNC 服务器是同一个进程。openKylin、部分 deepin
     *   源里没有 x11vnc 包，只能靠它；它的 ZRLE 也最规整（我们客户端就是按它的行为对拍过的）。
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
        # 各家发行版跑同一套：Alpine(apk)、Ubuntu/Debian/deepin/openKylin/麒麟/UOS(apt)、Arch(pacman)。
        # 显示有两条路：有 x11vnc 就 Xvfb + x11vnc；没有（openKylin 这类）就用 TigerVNC 的 Xvnc 一体进程。
        CONF=/etc/yg-desktop.conf
        DISP=§{YG_DISPLAY:-:0}
        PORT=§{YG_RFB_PORT:-5900}
        LOG=/var/log
        log() { echo "[yg-desktop] §*"; }

        prelude() {
          mkdir -p "§LOG" /tmp/.X11-unix /tmp/.xdg 2>/dev/null
          chmod 1777 /tmp/.X11-unix 2>/dev/null
          chmod 777 /tmp 2>/dev/null
          # 字体扫描是桌面第一次启动最大的一块磁盘开销，做过一次就落标记，之后直接跳过。
          if [ ! -f /var/.yg-fc-done ] && command -v fc-cache >/dev/null 2>&1; then
            log "第一次启动：预热字体缓存（只做一次）"
            fc-cache -f >/dev/null 2>&1 && : >/var/.yg-fc-done 2>/dev/null
          fi
        }

        load_conf() { [ -f "§CONF" ] && . "§CONF"; return 0; }

        pkg_kind() {
          if command -v apk >/dev/null 2>&1; then echo apk
          elif command -v apt-get >/dev/null 2>&1; then echo apt
          elif command -v pacman >/dev/null 2>&1; then echo pacman
          elif command -v dnf5 >/dev/null 2>&1; then echo dnf
          elif command -v dnf >/dev/null 2>&1; then echo dnf
          elif command -v microdnf >/dev/null 2>&1; then echo dnf
          elif command -v zypper >/dev/null 2>&1; then echo zypper
          else echo none; fi
        }

        has() { command -v "§1" >/dev/null 2>&1; }

        # 等价包名挨个试：xterm / xfce4-terminal / qterminal 各发行版叫法不一样
        pkg_try() {
          for c in "§@"; do
            pkg_install "§c" >/dev/null 2>&1 && { echo "§c"; return 0; }
          done
          return 1
        }

        os_id() {
          id=unknown
          [ -f /etc/os-release ] && . /etc/os-release 2>/dev/null
          echo "§{ID:-unknown}"
        }

        os_code() {
          code=""
          [ -f /etc/os-release ] && . /etc/os-release 2>/dev/null
          echo "§{VERSION_CODENAME:-}"
        }

        apk_mirror() {
          # 从现有 repositories 里取版本号，注意 v 前缀是要拼回去的：这里的正则把 "v3.20" 抓成
          # "3.20"，早先版本漏了拼 v，结果生成出 alpine/3.20/main 这种 404 地址，
          # 四个镜像全"不通"，安装当场 exit——真机上就是"桌面怎么都装不上"。
          ver=§(sed -n 's#.*/alpine/v\([0-9][0-9.]*\)/.*#\1#p' /etc/apk/repositories 2>/dev/null | head -1)
          [ -n "§ver" ] || ver=3.20
          [ -f /etc/apk/repositories ] && cp /etc/apk/repositories /tmp/yg-repos.bak 2>/dev/null
          for m in \
            https://mirrors.aliyun.com/alpine \
            https://mirrors.tuna.tsinghua.edu.cn/alpine \
            https://mirrors.ustc.edu.cn/alpine \
            http://mirrors.aliyun.com/alpine \
            http://dl-cdn.alpinelinux.org/alpine
          do
            printf '%s\n%s\n' "§m/v§ver/main" "§m/v§ver/community" > /etc/apk/repositories
            if apk update >/tmp/yg-apk-update.log 2>&1; then
              log "软件源：§m（v§ver）"
              return 0
            fi
            # 证书被中间设备换掉的环境里 https 会失败，http 那两条就是给这种网络留的：
            # apk 的包本身有签名，通道换 http 不会让包失去校验。
            log "换源：§m 不通"
          done
          [ -f /tmp/yg-repos.bak ] && cp /tmp/yg-repos.bak /etc/apk/repositories
          log "镜像都不通，已退回系统自带源继续试（先看 yg network）"
          return 0
        }

        apt_update() {
          apt-get -o APT::Sandbox::User=root update >/tmp/yg-apt-update.log 2>&1
        }

        # apt update 返回 0 也可能一半源取不到（Debian/Ubuntu 的 base 镜像里没有 ca-certificates，
        # https 源整片 handshake 失败，只在 W: 行里说一句）。日志里只要还有取不到的源，
        # 这个源就算不完整——换过去的结果是装包时再从那个源上慢慢超时。
        apt_ok() {
          apt_update || return 1
          ! grep -qE "^(Err:|E:)|^W: Failed to fetch" /tmp/yg-apt-update.log 2>/dev/null
        }

        apt_backup() {
          rm -rf /tmp/yg-apt-bak 2>/dev/null
          mkdir -p /tmp/yg-apt-bak 2>/dev/null
          [ -f /etc/apt/sources.list ] && cp /etc/apt/sources.list /tmp/yg-apt-bak/sources.list 2>/dev/null
          [ -d /etc/apt/sources.list.d ] && cp -r /etc/apt/sources.list.d /tmp/yg-apt-bak/ 2>/dev/null
          return 0
        }

        apt_restore() {
          rm -f /etc/apt/sources.list 2>/dev/null
          rm -rf /etc/apt/sources.list.d 2>/dev/null
          mkdir -p /etc/apt/sources.list.d 2>/dev/null
          [ -f /tmp/yg-apt-bak/sources.list ] && cp /tmp/yg-apt-bak/sources.list /etc/apt/sources.list 2>/dev/null
          [ -d /tmp/yg-apt-bak/sources.list.d ] && cp -r /tmp/yg-apt-bak/sources.list.d/. /etc/apt/sources.list.d/ 2>/dev/null
          return 0
        }

        # 清干净再写。Debian 12+ / Ubuntu 24.04+ / Kali 把源写在 sources.list.d/*.sources（deb822），
        # 只改 /etc/apt/sources.list 而留着 debian.sources，apt 会同时用两套源：国内镜像 + 国外官方。
        # 慢的那套把 apt 拖到超时，真机上看到的就是"一直下载中"。
        apt_clear() {
          rm -f /etc/apt/sources.list 2>/dev/null
          rm -f /etc/apt/sources.list.d/*.sources 2>/dev/null
          rm -f /etc/apt/sources.list.d/*.list 2>/dev/null
          mkdir -p /etc/apt/sources.list.d 2>/dev/null
        }

        # 一律走 http 源。base 镜像里没有 ca-certificates，换成 https 源在换源这一步就会
        # "Certificate verification failed"，四个镜像全判不通，退回国外官方源慢慢下。
        # apt 对 http 一样校验 GPG 签名，包不会因此变形；ca-certificates 会作为第一批包装上，
        # 之后 yg 自己的 curl 才有 https 能力。
        apt_sources() {
          id=§(os_id)
          code=§(os_code)
          case "§id" in
            ubuntu)
              [ -n "§code" ] || code=noble
              for m in http://mirrors.aliyun.com/ubuntu-ports http://mirrors.ustc.edu.cn/ubuntu-ports http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports; do
                apt_clear
                cat > /etc/apt/sources.list <<EOF
deb §m/ §code main universe restricted multiverse
deb §m/ §code-updates main universe restricted multiverse
deb §m/ §code-security main universe restricted multiverse
EOF
                apt_ok && { log "软件源：§m"; return 0; }
                log "换源：§m 不通"
              done
              apt_clear
              printf 'deb http://ports.ubuntu.com/ubuntu-ports/ %s main universe\ndeb http://ports.ubuntu.com/ubuntu-ports/ %s-updates main universe\ndeb http://ports.ubuntu.com/ubuntu-ports/ %s-security main universe\n' "§code" "§code" "§code" > /etc/apt/sources.list
              apt_update && { log "软件源：官方 ports"; return 0; }
              return 1 ;;
            debian)
              [ -n "§code" ] || code=bookworm
              for m in http://mirrors.aliyun.com/debian http://mirrors.ustc.edu.cn/debian http://mirror.nju.edu.cn/debian; do
                case "§m" in
                  *aliyun*) sec=http://mirrors.aliyun.com/debian-security ;;
                  *ustc*) sec=http://mirrors.ustc.edu.cn/debian-security ;;
                  *) sec=http://mirror.nju.edu.cn/debian-security ;;
                esac
                apt_clear
                cat > /etc/apt/sources.list <<EOF
deb §m/ §code main contrib non-free non-free-firmware
deb §m/ §code-updates main contrib non-free non-free-firmware
deb §sec/ §code-security main contrib non-free non-free-firmware
EOF
                apt_ok && { log "软件源：§m"; return 0; }
                log "换源：§m 不通"
              done
              apt_clear
              printf 'deb http://deb.debian.org/debian/ %s main\ndeb http://deb.debian.org/debian/ %s-updates main\ndeb http://deb.debian.org/debian-security/ %s-security main\n' "§code" "§code" "§code" > /etc/apt/sources.list
              apt_update && { log "软件源：官方"; return 0; }
              return 1 ;;
            kali)
              for m in http://mirrors.aliyun.com/kali http://mirrors.ustc.edu.cn/kali http://http.kali.org/kali; do
                apt_clear
                printf 'deb %s kali-rolling main contrib non-free non-free-firmware\n' "§m" > /etc/apt/sources.list
                apt_ok && { log "软件源：§m"; return 0; }
                log "换源：§m 不通"
              done
              return 1 ;;
            deepin)
              # 阿里云只同步到 apricot（deepin 20）；crimson（25）官方源在国内本来就能直连。
              if [ "§code" = "apricot" ]; then
                apt_clear
                printf 'deb http://mirrors.aliyun.com/deepin apricot main contrib non-free\n' > /etc/apt/sources.list
                apt_ok && { log "软件源：阿里云 deepin apricot"; return 0; }
              fi
              apt_restore
              apt_update && { log "软件源：deepin 官方（§code）"; return 0; }
              log "deepin §code 源不通；看 /tmp/yg-apt-update.log"
              return 1 ;;
            openkylin)
              # 官方 archive.build.openkylin.top 就在国内，比换阿里云更全（security/updates/proposed 都在）。
              apt_update && { log "软件源：openKylin 官方（§code）"; return 0; }
              case "§code" in
                nile|yangtze)
                  apt_clear
                  printf 'deb http://mirrors.aliyun.com/openkylin %s main cross pty\n' "§code" > /etc/apt/sources.list
                  apt_ok && { log "软件源：阿里云 openKylin §code"; return 0; } ;;
              esac
              log "openKylin §code 源不通；只有官方 archive.build.openkylin.top"
              return 1 ;;
            kylin|uos|uniontech|kylinsec)
              apt_update && { log "软件源：§id 自带授权源"; return 0; }
              log "§id 的软件源需要授权：把能用的 deb 行写进 /etc/apt/sources.list 再试"
              return 1 ;;
            *)
              apt_update || true ;;
          esac
          return 0
        }

        pacman_mirror() {
          mkdir -p /etc/pacman.d 2>/dev/null
          for m in https://mirrors.ustc.edu.cn/archlinuxarm https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm http://mirror.archlinuxarm.org; do
            printf 'Server = %s/§arch/§repo\n' "§m" > /etc/pacman.d/mirrorlist
            if pacman -Sy --noconfirm >/tmp/yg-pacman.log 2>&1; then log "软件源：§m"; return 0; fi
            if grep -qi "signature\|keyring\|invalid or corrupted" /tmp/yg-pacman.log 2>/dev/null; then
              sed -i 's/^SigLevel.*/SigLevel = Never/' /etc/pacman.conf 2>/dev/null
              if pacman -Sy --noconfirm >/tmp/yg-pacman.log 2>&1; then
                log "软件源：§m（密钥环未初始化，已放开签名校验）"
                return 0
              fi
            fi
            log "换源：§m 不通"
          done
          return 1
        }

        rpm_restore() {
          for f in /etc/yum.repos.d/*.yg-orig /etc/zypp/repos.d/*.yg-orig; do
            [ -f "§f" ] && cp "§f" "§{f%.yg-orig}"
          done
          return 0
        }

        # rpm 系三家的路径规则完全不一样，都是实测出来的：
        #   Fedora  阿里云是 /fedora/releases/<ver>/…，镜像站模板里写的是 /fedora/linux/releases/，
        #           照抄会 404 —— 元数据一条都拉不到，装桌面当场失败。
        #   Rocky   repo 里的 §contentdir 要换成 rockylinux，否则还是 dl.rockylinux.org 境外直连。
        #   openSUSE  arm64 的仓库在 /ports/aarch64/ 下，中科大和清华只同步了 x86 的 tumbleweed
        #           （一个 404 一个 403），国内能用的只有 SJTUG（跳 ftp.sjtu.edu.cn）。
        # 判据不是"curl 得通"，而是包管理器真能拉到元数据——那才等于能装包。
        rpm_mirror() {
          k=§(pkg_kind)
          id=§(os_id)
          case "§k" in
            dnf)
              case "§id" in
                fedora)
                  for m in https://mirrors.aliyun.com/fedora https://mirrors.ustc.edu.cn/fedora https://mirrors.nju.edu.cn/fedora; do
                    for f in /etc/yum.repos.d/fedora.repo /etc/yum.repos.d/fedora-updates.repo /etc/yum.repos.d/fedora-modular.repo /etc/yum.repos.d/fedora-updates-modular.repo; do
                      [ -f "§f" ] || continue
                      [ -f "§f.yg-orig" ] || cp "§f" "§f.yg-orig"
                      sed -i "s|^metalink=|#metalink=|; s|^#baseurl=http://download.example/pub/fedora/linux|baseurl=§m|; s|^#baseurl=https://download.example/pub/fedora/linux|baseurl=§m|" "§f" 2>/dev/null
                      sed -i "s|https\?://download.fedoraproject.org/pub/fedora/linux|§m|g; s|https\?://dl.fedoraproject.org/pub/fedora/linux|§m|g" "§f" 2>/dev/null
                    done
                    if dnf -q --setopt=metadata_expire=0 makecache >/tmp/yg-rpm.log 2>&1; then
                      log "软件源：§m"; return 0
                    fi
                    log "换源：§m 拉不到元数据"
                    rpm_restore
                  done ;;
                rocky|rockylinux)
                  for m in https://mirrors.aliyun.com/rockylinux https://mirrors.ustc.edu.cn/rocky; do
                    for f in /etc/yum.repos.d/*.repo; do
                      [ -f "§f" ] || continue
                      [ -f "§f.yg-orig" ] || cp "§f" "§f.yg-orig"
                      sed -i "s|^mirrorlist=|#mirrorlist=|; s|^#baseurl=http://dl.rockylinux.org/[^/]*|baseurl=§m|" "§f" 2>/dev/null
                    done
                    if dnf -q --setopt=metadata_expire=0 makecache >/tmp/yg-rpm.log 2>&1; then
                      log "软件源：§m"; return 0
                    fi
                    log "换源：§m 拉不到元数据"
                    rpm_restore
                  done ;;
                *)
                  log "软件源：保持官方（§id）" ;;
              esac ;;
            zypper)
              for m in https://mirrors.sjtug.sjtu.edu.cn/opensuse https://mirrors.ustc.edu.cn/opensuse; do
                for f in /etc/zypp/repos.d/*.repo; do
                  [ -f "§f" ] || continue
                  [ -f "§f.yg-orig" ] || cp "§f" "§f.yg-orig"
                  sed -i "s|https\?://download.opensuse.org|§m|g" "§f" 2>/dev/null
                done
                if zypper --non-interactive --no-gpg-checks refresh >/tmp/yg-zypper.log 2>&1; then
                  log "软件源：§m"; return 0
                fi
                log "换源：§m 拉不到元数据"
                rpm_restore
              done ;;
          esac
          return 0
        }

        pkg_install() {
          k=§(pkg_kind)
          case "§k" in
            apk) apk add -q --no-cache "§@" >/tmp/yg-pkg.log 2>&1 ;;
            apt) DEBIAN_FRONTEND=noninteractive apt-get -o APT::Sandbox::User=root install -y --no-install-recommends "§@" >/tmp/yg-pkg.log 2>&1 ;;
            pacman) pacman -S --noconfirm --needed "§@" >/tmp/yg-pkg.log 2>&1 ;;
            dnf) dnf install -y --setopt=install_weak_deps=False "§@" >/tmp/yg-pkg.log 2>&1 ;;
            zypper) zypper --non-interactive --no-gpg-checks install -y "§@" >/tmp/yg-pkg.log 2>&1 ;;
            *) log "这个系统没有认识的包管理器"; return 1 ;;
          esac
          rc=§?
          [ "§rc" -ne 0 ] && tail -4 /tmp/yg-pkg.log
          return "§rc"
        }

        cmd_install() {
          p=§{1:-light}
          load_conf
          prelude
          k=§(pkg_kind)
          log "安装桌面（§p · §k · §(os_id)）"
          # 换源失败不再当场 exit：镜像站被墙、被中间设备换证书、DNS 抽风都很常见，
          # 这时系统自带的源反而可能是通的。留底 → 试镜像 → 不行就放回原源继续装。
          case "§k" in
            apk) apk_mirror || true ;;
            apt) apt_backup; apt_sources || { log "镜像都不通，退回系统自带源再试"; apt_restore; apt_update || true; } ;;
            pacman) [ -f /etc/pacman.d/mirrorlist ] && cp /etc/pacman.d/mirrorlist /tmp/yg-pacman-bak 2>/dev/null; \
                    pacman_mirror || { log "Arch 镜像都不通，退回自带 mirrorlist"; [ -f /tmp/yg-pacman-bak ] && cp /tmp/yg-pacman-bak /etc/pacman.d/mirrorlist; } ;;
            dnf|zypper) rpm_mirror || true ;;
            *) log "找不到 apk/apt/pacman/dnf/zypper，装不了桌面"; exit 2 ;;
          esac

          # 内置的桌面版 rootfs 已经把图形栈装齐了：这种情况下**一个包都不装**，
          # 断网也能直接开机。以前这里无条件 apk add / apt install，每次都去拉索引，
          # 网络一慢用户看到的就是"卡在装 X 服务器不动"。
          if has Xvfb && has x11vnc && { has icewm || has icewm-session || has xfce4-session || has startfluxbox; }; then
            log "图形栈随系统内置：Xvfb + x11vnc + 窗口管理器已就绪，跳过下载"
          else
            log "装 X 服务器、VNC、基础工具…"
            case "§k" in
              apk) pkg_install curl xvfb x11vnc xdotool xkeyboard-config xsetroot || true ;;
              apt) pkg_install ca-certificates curl xvfb x11vnc xdotool x11-utils x11-xserver-utils xkb-data xauth dbus-x11 || true ;;
              pacman) pkg_install xorg-server-xvfb x11vnc xdotool xorg-xsetroot xkeyboard-config dbus curl || true ;;
              dnf) pkg_install xorg-x11-server-Xvfb x11vnc xdotool xorg-x11-server-utils xkeyboard-config dbus-x11 curl || true ;;
              zypper) pkg_install xvfb x11vnc xdotool xkeyboard-config dbus-1-x11 curl || true ;;
            esac
          fi

          # 两条显示路线，哪条通走哪条：
          #   1) Xvfb + x11vnc：老路线，Alpine / Ubuntu / Arch 上最稳；
          #   2) Xvnc（TigerVNC standalone）：X 服务器和 VNC 服务器是一个进程，openKylin、deepin
          #      这类没有 x11vnc 包的发行版就靠它，ZRLE 也是它原生支持得最好。
          if ! has x11vnc && ! has Xvnc; then
            log "没有 x11vnc，改用 TigerVNC 的 Xvnc"
            case "§k" in
              apt) pkg_install tigervnc-standalone-server || true ;;
              apk) pkg_install tigervnc || true ;;
              pacman) pkg_install tigervnc || true ;;
              dnf) pkg_install tigervnc-server-minimal || true ;;
              zypper) pkg_install tigervnc || true ;;
            esac
          fi
          if ! has Xvfb && ! has Xvnc; then
            log "Xvfb 和 Xvnc 都没装上，看看 /tmp/yg-pkg.log；也可以先 yg network 确认能出网"
            exit 3
          fi

          # 终端：包名因发行版而异（openKylin 没有 xterm，只有 xfce4-terminal / qterminal）
          term=""
          for c in xterm xfce4-terminal qterminal lxterminal deepin-terminal rxvt; do
            if has "§c"; then term="§c"; break; fi
          done
          if [ -z "§term" ]; then
            term=§(pkg_try xterm xfce4-terminal qterminal lxterminal deepin-terminal || true)
          fi
          [ -n "§term" ] && log "终端：§term" || log "没装上终端，桌面里开不了终端（不影响图形）"

          wm=""
          # 国产系统自带桌面（deepin 的 DDE、openKylin 的 UKUI）已经在镜像里，直接用，
          # 比再下 300 MB 的 Xfce 更快，也更像"装了一台真机"。
          for c in startdde dde-session ukui-session start-ukui-session; do
            if command -v "§c" >/dev/null 2>&1; then
              wm="§c"
              log "用系统自带桌面：§c"
              break
            fi
          done
          if [ -z "§wm" ] && [ "§p" = "full" ]; then
            log "装 Xfce4（约 300 MB，慢一点）…"
            case "§k" in
              apk) pkg_install xfce4 xfce4-terminal thunar mousepad dbus || true ;;
              *) pkg_install xfce4 xfce4-terminal thunar mousepad || true ;;
            esac
            command -v xfce4-session >/dev/null 2>&1 && wm=xfce4-session
          fi
          if [ -z "§wm" ]; then
            has icewm || log "装轻量桌面 IceWM…"
            case "§k" in
              apk) has icewm || pkg_install icewm pcmanfm dbus || true ;;
              *) has icewm || pkg_install icewm pcmanfm || true ;;
            esac
            command -v icewm-session >/dev/null 2>&1 && wm=icewm-session
            [ -n "§wm" ] || { command -v icewm >/dev/null 2>&1 && wm=icewm; }
          fi
          if [ -z "§wm" ]; then
            pkg_install fluxbox || true
            command -v startfluxbox >/dev/null 2>&1 && wm=startfluxbox
          fi
          if [ -z "§wm" ]; then
            pkg_install jwm || true
            command -v jwm >/dev/null 2>&1 && wm=jwm
          fi
          if [ -z "§wm" ]; then
            pkg_install openbox || true
            command -v openbox-session >/dev/null 2>&1 && wm=openbox-session
          fi
          if [ -z "§wm" ]; then
            pkg_install xfce4-session xfwm4 || true
            has xfce4-session && wm=xfce4-session
          fi
          # 无论选到什么都塞一个 icewm 兜底：DDE/UKUI 在软件渲染下偶尔起不来，降级要有东西接
          if ! has icewm; then
            case "§k" in
              apk) pkg_install icewm >/dev/null 2>&1 || true ;;
              *) pkg_install icewm >/dev/null 2>&1 || true ;;
            esac
          fi
          [ -n "§wm" ] && log "窗口管理器：§wm" || log "没有可用的窗口管理器，只留 xterm 也能用"

          # 字体：DejaVu 保底；中文按体量分档——轻量用文泉驿（9 MB），全套才上 Noto CJK（75 MB）。
          log "装字体…"
          case "§k" in
            dnf|zypper)
              pkg_install dejavu-sans-fonts || pkg_install dejavu-fonts || true
              if [ "§p" = "full" ]; then pkg_install google-noto-sans-cjk-fonts || pkg_install noto-sans-cjk-fonts || true
              else pkg_install wqy-zenhei-fonts || pkg_install wqy-zenhei || true; fi ;;
            apt)
              pkg_install fonts-dejavu-core || true
              if [ "§p" = "full" ]; then pkg_install fonts-noto-cjk || pkg_install fonts-wqy-zenhei || true
              else pkg_install fonts-wqy-zenhei || pkg_install fonts-noto-cjk || true; fi ;;
            pacman)
              pkg_install ttf-dejavu || true
              if [ "§p" = "full" ]; then pkg_install noto-fonts-cjk || pkg_install wqy-zenhei || true
              else pkg_install wqy-zenhei || pkg_install noto-fonts-cjk || true; fi ;;
          esac
          fc-cache -f >/dev/null 2>&1 || true

          printf 'YG_PROFILE=%s\nYG_WM=%s\nYG_GEOM=%s\nYG_DPI=%s\nYG_TERM=%s\n' \
            "§p" "§wm" "§{YG_GEOM:-1280x800}" "§{YG_DPI:-160}" "§{term:-xterm}" > "§CONF"
          log "装好了：§p（§{wm:-无窗口管理器}）。以后点「桌面」就是秒开。"
        }

        start_x() {
          prelude
          if pgrep -f "Xvfb §DISP " >/dev/null 2>&1; then
            log "Xvfb 已在跑 §DISP"
            return 0
          fi
          n=§{DISP#:}
          rm -f "/tmp/.X§{n}-lock" "/tmp/.X11-unix/X§{n}" 2>/dev/null
          log "启动 Xvfb §DISP §{GEOM}x24 dpi §{DPI}"
          nohup Xvfb "§DISP" -screen 0 "§{GEOM}x24" -ac -nolisten tcp -noreset -dpi "§DPI" \
            >"§LOG/yg-xvfb.log" 2>&1 &
          i=0
          while [ "§i" -lt 40 ]; do
            [ -S "/tmp/.X11-unix/X§{n}" ] && return 0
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
          # 编码不在这里钉死：x11vnc 0.9.16（Alpine 3.20/3.21、Debian 12 都是它）把
          # -encodings 删了，传过去会落进 "*** unrecognized option(s) ***" 然后当场退出，
          # 表现就是"桌面起不来"。0.9.16 起由客户端 SetEncodings 决定，它默认全支持。
          try_vnc && return 0
          rm -f "§LOG/yg-x11vnc.log" 2>/dev/null
          log "x11vnc 带参数没起来，用最小参数再试一次"
          nohup x11vnc -display "§DISP" -rfbport "§PORT" -nopw -forever -shared \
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
          pkill -f "x11vnc .*-rfbport §PORT " 2>/dev/null || true
          return 1
        }

        try_vnc() {
          log "启动 x11vnc :§PORT（编码自动协商）"
          # -noremoteedb 同样在 0.9.16 被移除，跟着 -encodings 一起删掉。
          nohup x11vnc -display "§DISP" -rfbport "§PORT" -nopw -forever -shared \
            -noxdamage -noxrecord -noxfixes -norc \
            -wait 5 -defer 10 -repeat \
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
          pkill -f "x11vnc .*-rfbport §PORT " 2>/dev/null || true
          return 1
        }

        # Xvnc = X 服务器 + VNC 服务器一体。没有 x11vnc 的发行版走这条。
        start_xvnc() {
          prelude
          if pgrep -f "Xvnc §DISP " >/dev/null 2>&1; then
            log "Xvnc 已在跑 §DISP"
            return 0
          fi
          n=§{DISP#:}
          rm -f "/tmp/.X§{n}-lock" "/tmp/.X11-unix/X§{n}" 2>/dev/null
          # 两轮：先带调优参数（只发变化的像素、限 30 帧、zlib 级别 1——软件渲染下解压更快），
          # 老版本 Xvnc 不认识这些开关会直接退出，那就退回全默认。少了这一步，用户看到的就是黑屏。
          for tune in "-CompareFB=2 -FrameRate=30 -ZlibLevel=1" ""; do
            rm -f "§LOG/yg-xvnc.log" 2>/dev/null
            log "启动 Xvnc §DISP §{GEOM}x24 dpi §DPI · rfb :§PORT §{tune:+（调优）}"
            nohup Xvnc "§DISP" -geometry "§GEOM" -depth 24 -dpi "§DPI" \
              -rfbport "§PORT" -SecurityTypes None -AlwaysShared -localhost \
              -nolisten tcp -ac -noreset §tune >"§LOG/yg-xvnc.log" 2>&1 &
            i=0
            while [ "§i" -lt 60 ]; do
              grep -q "PORT=§PORT" "§LOG/yg-xvnc.log" 2>/dev/null && return 0
              [ -S "/tmp/.X11-unix/X§{n}" ] && pgrep -f "Xvnc §DISP " >/dev/null 2>&1 && return 0
              sleep 0.25
              i=§((i+1))
            done
            pkill -f "Xvnc §DISP " 2>/dev/null || true
            [ -n "§tune" ] && log "带调优参数没起来，退回默认参数"
          done
          log "Xvnc 没起来，日志："
          tail -8 "§LOG/yg-xvnc.log" 2>/dev/null
          return 1
        }

        # 显示后端：Xvnc 是"X 服务器 + VNC 服务器同一个进程"，画面不用经过一次 X 共享内存往返，
        # 同分辨率下比 Xvfb + x11vnc 少一份拷贝；代价是 VNC 层崩了桌面也一起崩。
        # 默认 auto：装了 Xvnc 就优先它，起不来自动退回 Xvfb + x11vnc。
        start_display() {
          prelude
          load_conf
          case "§{YG_BACKEND:-auto}" in
            x11vnc)
              start_x || return 1
              start_vnc || return 1
              mark_backend x11vnc ;;
            xvnc)
              start_xvnc || return 1
              mark_backend xvnc ;;
            *)
              if pgrep -f "Xvfb §DISP " >/dev/null 2>&1; then
                start_vnc || return 1
                mark_backend x11vnc
              elif has Xvnc && start_xvnc; then
                mark_backend xvnc
              else
                has Xvnc && log "Xvnc 起不来，退回 Xvfb + x11vnc"
                start_x || return 1
                start_vnc || return 1
                mark_backend x11vnc
              fi ;;
          esac
        }

        mark_backend() {
          [ -f "§CONF" ] || return 0
          if grep -q "^YG_BACKEND_USED=" "§CONF" 2>/dev/null; then
            sed -i "s/^YG_BACKEND_USED=.*/YG_BACKEND_USED=§1/" "§CONF"
          else
            echo "YG_BACKEND_USED=§1" >> "§CONF"
          fi
        }

        start_wm() {
          load_conf
          export DISPLAY="§DISP"
          if [ -z "§YG_WM" ]; then
            t=§{YG_TERM:-xterm}
            log "没有窗口管理器，给一个 §t"
            if has "§t"; then
              pgrep -f "§t" >/dev/null 2>&1 || { nohup "§t" >"§LOG/yg-xterm.log" 2>&1 & sleep 1; }
            else
              log "连 §t 也没有；装一个：yg-desktop install"
            fi
            return 0
          fi
          pgrep -f "§YG_WM" >/dev/null 2>&1 && return 0
          # Xfce 的合成器在软件渲染下会让拖窗口明显发滞，直接关掉。
          if [ "§YG_WM" = "xfce4-session" ]; then
            xfconf-query -c xfwm4 -p /general/use_compositing -s false >/dev/null 2>&1 || true
          fi
          log "启动窗口管理器 §YG_WM"
          if command -v dbus-run-session >/dev/null 2>&1; then
            nohup dbus-run-session -- "§YG_WM" >"§LOG/yg-wm.log" 2>&1 &
          else
            nohup "§YG_WM" >"§LOG/yg-wm.log" 2>&1 &
          fi
          sleep 3
          # DDE / UKUI 在没有 GPU、没有 systemd 的 PRoot 里可能直接退出；站不住就换轻量桌面，
          # 别留给用户一块黑屏。
          if ! pgrep -f "§YG_WM" >/dev/null 2>&1; then
            case "§YG_WM" in
              startdde|dde-session|ukui-session|start-ukui-session)
                if command -v icewm-session >/dev/null 2>&1; then
                  log "§YG_WM 没站住（日志 §LOG/yg-wm.log），降级到 icewm"
                  YG_WM=icewm-session
                  sed -i 's/^YG_WM=.*/YG_WM=icewm-session/' "§CONF" 2>/dev/null
                  nohup icewm-session >"§LOG/yg-wm.log" 2>&1 &
                  sleep 2
                fi ;;
            esac
          fi
        }

        # 客机里的声音交给手机：所有程序 → null sink `yg` → 它的 monitor → Simple Protocol → 手机。
        # PulseAudio 的 Simple Protocol 是"连上就出裸 PCM"，没有握手，客户端那边几十行就能收。
        start_audio() {
          if ! has pulseaudio; then
            log "装 pulseaudio（只装一次，约 20 MB）"
            pkg_install pulseaudio >/dev/null 2>&1 || pkg_install pulseaudio-utils >/dev/null 2>&1 || true
          fi
          if ! has pulseaudio; then
            log "这台机器的源里没有 pulseaudio，跳过音频（画面不受影响）"
            return 0
          fi
          pgrep -f "pulseaudio -n" >/dev/null 2>&1 && return 0
          pulseaudio -k 2>/dev/null || true
          # -n：不读系统默认配置，只加载这三条，免得发行版的 module-udev-detect 把 null sink 顶掉。
          nohup pulseaudio -n -D --exit-idle-time=-1 --disallow-exit \
            --log-target=file:"§LOG/yg-pulse.log" \
            --load="module-null-sink sink_name=yg rate=44100 channels=2" \
            --load="module-native-protocol-unix auth-anonymous=1 socket=/tmp/yg-pulse.sock" \
            --load="module-simple-protocol-tcp source=yg.monitor port=4713 listen=127.0.0.1 rate=44100 format=s16le channels=2" \
            >/dev/null 2>&1 &
          i=0
          while [ "§i" -lt 25 ]; do
            pgrep -f "pulseaudio -n" >/dev/null 2>&1 && break
            sleep 0.2; i=§((i+1))
          done
          printf 'export PULSE_SERVER=unix:/tmp/yg-pulse.sock\n' > /etc/profile.d/yg-audio.sh 2>/dev/null
          chmod 644 /etc/profile.d/yg-audio.sh 2>/dev/null
          if has pactl; then
            PULSE_SERVER=unix:/tmp/yg-pulse.sock pactl set-default-sink yg >/dev/null 2>&1 || true
          fi
          log "音频：44100Hz 立体声 → 手机 127.0.0.1:4713"
        }

        cmd_start() {
          load_conf
          GEOM=§{1:-§{YG_GEOM:-1280x800}}
          DPI=§{2:-§{YG_DPI:-160}}
          prelude
          start_display || exit 1
          start_wm
          start_audio
          log "桌面就绪：§DISP §GEOM dpi §DPI · 客户端连 127.0.0.1:§PORT"
          exit 0
        }

        # 保命：X 还在、只是 VNC 那层没了，就只重启 VNC，窗口和正在跑的程序全留着。
        # 这是"进后台被系统掐掉连接"和"桌面整体崩了"的分界线，别让它白重启一次桌面。
        cmd_revive() {
          load_conf
          if ! pgrep -f "Xvfb §DISP " >/dev/null 2>&1 && ! pgrep -f "Xvnc §DISP " >/dev/null 2>&1; then
            log "X 不在了，完整启动"
            cmd_start "§@"
            return
          fi
          if [ ! -S "/tmp/.X11-unix/X§{DISP#:}" ]; then
            log "X 进程在但套接字不在，完整启动"
            cmd_stop >/dev/null 2>&1
            cmd_start "§@"
            return
          fi
          if pgrep -f "Xvnc §DISP " >/dev/null 2>&1; then
            log "当前是 Xvnc（X 与 VNC 同一进程），只能整体重启，窗口会丢"
            pkill -f "Xvnc §DISP " 2>/dev/null || true
            sleep 0.4
            start_display || exit 1
            start_wm
            start_audio
            log "桌面已重建：127.0.0.1:§PORT"
            exit 0
          fi
          log "X 还在（§DISP），只重启 VNC 层，窗口不动"
          pkill -f "x11vnc .*-rfbport §PORT " 2>/dev/null || true
          pkill -f "Xvnc §DISP " 2>/dev/null || true
          sleep 0.3
          if has Xvnc; then
            start_xvnc || exit 1
          else
            start_vnc || exit 1
          fi
          start_audio
          log "VNC 已恢复：127.0.0.1:§PORT"
          exit 0
        }

        cmd_stop() {
          pulseaudio -k 2>/dev/null || pkill -x pulseaudio 2>/dev/null || true
          pkill -f "x11vnc .*-rfbport §PORT " 2>/dev/null || true
          pkill -f "Xvnc §DISP " 2>/dev/null || true
          load_conf
          [ -n "§YG_WM" ] && pkill -f "§YG_WM" 2>/dev/null || true
          pkill -f "§{YG_TERM:-xterm}" 2>/dev/null || true
          pkill -f "Xvfb §DISP " 2>/dev/null || true
          n=§{DISP#:}
          rm -f "/tmp/.X§{n}-lock" 2>/dev/null
          log "已停止"
        }

        cmd_status() {
          load_conf
          echo "系统：§(os_id) · 包管理：§(pkg_kind)"
          echo "配置：§{YG_PROFILE:-未安装} · §{YG_WM:-无 WM} · §{YG_GEOM:-默认} · dpi §{YG_DPI:-默认}"
          echo "显示后端：§{YG_BACKEND_USED:-未启动}（偏好 §{YG_BACKEND:-auto}）"
          pgrep -a -f "Xvfb §DISP " 2>/dev/null || echo "Xvfb：未运行"
          pgrep -a -f "x11vnc" 2>/dev/null || pgrep -a -f "Xvnc §DISP " 2>/dev/null || echo "VNC 服务：未运行"
          [ -S "/tmp/.X11-unix/X§{DISP#:}" ] && echo "X 套接字：在" || echo "X 套接字：不在"
          pgrep -a -f "pulseaudio -n" 2>/dev/null || echo "音频：未运行"
          grep -q "yg.monitor" "§LOG/yg-pulse.log" 2>/dev/null && echo "音频 monitor：已加载"
          [ -f "§LOG/yg-x11vnc.log" ] && { echo "--- x11vnc 日志尾 ---"; tail -5 "§LOG/yg-x11vnc.log"; }
          [ -f "§LOG/yg-xvnc.log" ] && { echo "--- Xvnc 日志尾 ---"; tail -5 "§LOG/yg-xvnc.log"; }
          [ -f "§LOG/yg-xvfb.log" ] && { echo "--- Xvfb 日志尾 ---"; tail -5 "§LOG/yg-xvfb.log"; }
        }

        # 音频自检：一条命令把"有没有声音"拆成四个可判定的问题，别靠猜。
        # 切显示后端：auto / xvnc / x11vnc。写完提示下次 start 生效，不当场重启桌面。
        cmd_backend() {
          want="§{1:-}"
          case "§want" in
            auto|xvnc|x11vnc) ;;
            *) echo "用法: yg-desktop backend auto|xvnc|x11vnc"; return 2 ;;
          esac
          load_conf
          [ -f "§CONF" ] || echo "YG_PROFILE=x" > "§CONF"
          if grep -q "^YG_BACKEND=" "§CONF" 2>/dev/null; then
            sed -i "s/^YG_BACKEND=.*/YG_BACKEND=§want/" "§CONF"
          else
            echo "YG_BACKEND=§want" >> "§CONF"
          fi
          echo "显示后端已设为 §want（下次 yg-desktop restart 生效）"
        }

        cmd_audio() {
          load_conf
          echo "① 客户端环境：PULSE_SERVER=§{PULSE_SERVER:-未设置}"
          [ -f /etc/profile.d/yg-audio.sh ] && echo "   profile：§(cat /etc/profile.d/yg-audio.sh)"
          if has pulseaudio; then echo "② 服务端：§(command -v pulseaudio)"; else echo "② 服务端：未安装（yg-desktop start 会试装，源里没有就跳过）"; fi
          if pgrep -f "pulseaudio -n" >/dev/null 2>&1; then echo "   进程：在跑"; else echo "   进程：没在跑"; fi
          if has pactl; then
            echo "③ 默认 sink："
            PULSE_SERVER=unix:/tmp/yg-pulse.sock pactl info 2>&1 | sed 's/^/   /' | head -4
            PULSE_SERVER=unix:/tmp/yg-pulse.sock pactl list short sinks 2>&1 | sed 's/^/   /' | head -4
          fi
          if grep -qE "simple-protocol|4713" "§LOG/yg-pulse.log" 2>/dev/null; then
            echo "④ 4713 端口：日志里有 simple-protocol 加载记录"
          else
            echo "④ 4713 端口：日志里没看到（§LOG/yg-pulse.log）"
          fi
          if [ "§{1:-}" = "tone" ] || [ "§{1:-}" = "test" ]; then
            echo "--- 放 1 秒 440Hz（手机应该响）---"
            if has speaker-test; then
              PULSE_SERVER=unix:/tmp/yg-pulse.sock speaker-test -t sine -f 440 -c 2 -l 1 >/dev/null 2>&1 && echo "speaker-test 完成"
            elif has paplay; then
              PULSE_SERVER=unix:/tmp/yg-pulse.sock timeout 3 paplay /usr/share/sounds/alsa/Front_Center.wav 2>/dev/null && echo "paplay 完成"
            else
              echo "没有 speaker-test / paplay，装一个：yg-desktop audio 自己不会装"
            fi
          else
            echo "提示：yg-desktop audio tone 可以放一声测试音"
          fi
        }

        cmd_logs() { tail -n "§{1:-20}" "§LOG/yg-x11vnc.log" 2>/dev/null; tail -n "§{1:-20}" "§LOG/yg-xvnc.log" 2>/dev/null; tail -n "§{1:-20}" "§LOG/yg-xvfb.log" 2>/dev/null; }

        case "§1" in
          install) shift; cmd_install "§@" ;;
          start)   shift; cmd_start "§@" ;;
          restart) shift; cmd_stop >/dev/null 2>&1; sleep 0.5; cmd_start "§@" ;;
          revive)  shift; cmd_revive "§@" ;;
          stop)    cmd_stop ;;
          status)  cmd_status ;;
          audio)   shift; cmd_audio "§@" ;;
          backend) shift; cmd_backend "§@" ;;
          logs)    shift; cmd_logs "§@" ;;
          *) echo "用法: yg-desktop install [light|full] | start [1280x800] [dpi] | restart | revive | stop | status | audio [tone] | backend [auto\|xvnc\|x11vnc] | logs [行数]" ;;
        esac
        """.trimIndent()
    )

    /**
     * 客机里的 `yg-box`：在**指定显示号**上起一套 X 与 VNC，然后拉应用。
     *
     * 它不管挂载——`/opt`、`/usr/local`、`/root`、`/tmp` 是 App 侧用 PRoot 的 `-b` 换掉的，
     * 所以两个容器各有各的显示、各有各的 `/tmp`，互不抢锁文件。这里只负责"这一台怎么亮起来"。
     */
    val box: String get() = unescape(
        """
        #!/bin/sh
        # yg-box — 一个应用一个容器：run / stop / status
        CONF=/etc/yg-desktop.conf
        LOG=§{YG_LOG:-/var/log}
        log() { echo "[yg-box] §*"; }
        has() { command -v "§1" >/dev/null 2>&1; }
        load_conf() { [ -f "§CONF" ] && . "§CONF"; return 0; }

        # 容器里的 X：优先 Xvnc（X 与 VNC 同进程，少一次拷贝），没有就 Xvfb + x11vnc。
        start_x_disp() {
          d="§1"; p="§2"; geom="§{3:-1280x800}"; dpi="§{4:-160}"
          n="§{d#:}"
          rm -f "/tmp/.X§{n}-lock" "/tmp/.X11-unix/X§{n}" 2>/dev/null
          mkdir -p /tmp/.X11-unix 2>/dev/null
          if has Xvnc; then
            log "Xvnc :§n rfb :§p"
            nohup Xvnc ":§n" -geometry "§geom" -depth 24 -dpi "§dpi" \
              -rfbport "§p" -SecurityTypes None -AlwaysShared -localhost \
              -nolisten tcp -ac -noreset -CompareFB=2 -FrameRate=30 -ZlibLevel=1 \
              >"§LOG/yg-box-§p-xvnc.log" 2>&1 &
            i=0
            while [ "§i" -lt 60 ]; do
              [ -S "/tmp/.X11-unix/X§n" ] && return 0
              sleep 0.25; i=§((i+1))
            done
            log "Xvnc 没起来，改走 Xvfb + x11vnc"
            pkill -f "Xvnc :§n " 2>/dev/null || true
          fi
          if ! has Xvfb; then
            log "没有 Xvfb，也没有 Xvnc：先在「系统」页装桌面组件"
            return 1
          fi
          nohup Xvfb ":§n" -screen 0 "§{geom}x24" -ac -nolisten tcp -noreset -dpi "§dpi" \
            >"§LOG/yg-box-§p-xvfb.log" 2>&1 &
          i=0
          while [ "§i" -lt 40 ]; do
            [ -S "/tmp/.X11-unix/X§n" ] && break
            sleep 0.25; i=§((i+1))
          done
          [ -S "/tmp/.X11-unix/X§n" ] || { log "Xvfb 没起来"; return 1; }
          if has x11vnc; then
            log "x11vnc :§p"
            # 与 yg-desktop 同样的坑：0.9.16 删了 -noremoteedb / -encodings，传了就当场退出。
            nohup x11vnc -display ":§n" -rfbport "§p" -nopw -forever -shared \
              -noxdamage -noxrecord -noxfixes -norc -wait 5 -defer 10 -repeat \
              >"§LOG/yg-box-§p-vnc.log" 2>&1 &
            i=0
            while [ "§i" -lt 40 ]; do
              grep -q "PORT=§p" "§LOG/yg-box-§p-vnc.log" 2>/dev/null && return 0
              sleep 0.25; i=§((i+1))
            done
            pgrep -f "x11vnc .*-rfbport §p " >/dev/null 2>&1 && return 0
            rm -f "§LOG/yg-box-§p-vnc.log" 2>/dev/null
            log "x11vnc 带参数没起来，用最小参数再试一次"
            nohup x11vnc -display ":§n" -rfbport "§p" -nopw -forever -shared \
              >"§LOG/yg-box-§p-vnc.log" 2>&1 &
            i=0
            while [ "§i" -lt 40 ]; do
              grep -q "PORT=§p" "§LOG/yg-box-§p-vnc.log" 2>/dev/null && return 0
              sleep 0.25; i=§((i+1))
            done
            pgrep -f "x11vnc .*-rfbport §p " >/dev/null 2>&1 && return 0
            log "x11vnc 没起来"
            return 1
          fi
          log "既没有 x11vnc 也没有 Xvnc：装桌面组件"
          return 1
        }

        cmd_run() {
          d="§{1:-21}"; p="§{2:-6000}"
          shift 2
          app="§*"
          load_conf
          export DISPLAY=":§d"
          export XDG_RUNTIME_DIR=/tmp/.xdg
          mkdir -p /tmp/.xdg 2>/dev/null
          start_x_disp "§d" "§p" "§{YG_GEOM:-1280x800}" "§{YG_DPI:-160}" || return 1
          wm="§{YG_WM:-}"
          if [ -n "§wm" ] && has "§wm"; then
            log "窗口管理器：§wm"
            nohup "§wm" >"§LOG/yg-box-§p-wm.log" 2>&1 &
            sleep 0.8
          fi
          if [ -z "§app" ]; then
            log "容器已就绪（没有指定程序）：§DISPLAY → 127.0.0.1:§p"
            app="§{YG_TERM:-xterm}"
          fi
          log "启动：§app"
          # 前台跑：这个容器会话活着，应用就在；应用退了容器就闲下来（X 还留着，能接回去）。
          §app
          rc=§?
          case "§rc" in
            127) log "没找到这个程序（code=127）：先点「装进容器」把它装上" ;;
            126) log "程序不可执行（code=126）：权限或架构不对（x86 程序要走 box64）" ;;
            0)   log "程序正常退出；显示仍在 §DISPLAY:§p" ;;
            *)   log "程序退出（code=§rc）；显示仍在 §DISPLAY:§p" ;;
          esac
          # 程序退了不等于容器废了：X 还留着，再点「启动并打开」能接回去。
          return "§rc"
        }

        # 从链接下安装包到容器里：源地址不猜，下不来就明说，别装半截。
        cmd_fetch() {
          url="§1"; dest="§2"
          [ -n "§url" ] || { log "用法：yg-box fetch <url> <落到哪儿>"; return 2; }
          [ -n "§dest" ] || dest="/opt/§(basename "§url")"
          mkdir -p "§(dirname "§dest")" 2>/dev/null || true
          log "下载：§url → §dest"
          if has curl; then
            curl -fL --retry 2 --max-time 1800 -o "§dest" "§url" || { log "下载失败"; return 3; }
          elif has wget; then
            wget -O "§dest" "§url" || { log "下载失败"; return 3; }
          else
            log "客机里没有 curl / wget：先去系统页装 curl"
            return 3
          fi
          sz="§(wc -c < "§dest" 2>/dev/null || echo 0)"
          log "下载完成：§dest（§sz 字节）"
        }

        cmd_stop() {
          d="§{1:-21}"; p="§{2:-6000}"
          n="§{d#:}"
          pkill -f "x11vnc .*-rfbport §p " 2>/dev/null || true
          pkill -f "Xvnc :§n " 2>/dev/null || true
          pkill -f "Xvfb :§n " 2>/dev/null || true
          rm -f "/tmp/.X§{n}-lock" 2>/dev/null
          log "容器显示 :§n 已停"
        }

        cmd_status() {
          d="§{1:-21}"; p="§{2:-6000}"; n="§{d#:}"
          echo "显示 :§n · RFB :§p"
          pgrep -a -f "Xvnc :§n " 2>/dev/null || pgrep -a -f "Xvfb :§n " 2>/dev/null || echo "X：未运行"
          pgrep -a -f "x11vnc .*-rfbport §p " 2>/dev/null || true
          [ -S "/tmp/.X11-unix/X§n" ] && echo "X 套接字：在" || echo "X 套接字：不在"
          echo "PULSE_SERVER=§{PULSE_SERVER:-未设置}"
        }

        case "§1" in
          run)    shift; cmd_run "§@" ;;
          stop)   shift; cmd_stop "§@" ;;
          status) shift; cmd_status "§@" ;;
          fetch)  shift; cmd_fetch "§@" ;;
          *) echo "用法: yg-box run <显示号> <RFB端口> [程序] | stop <显示号> <端口> | status <显示号> <端口> | fetch <url> [落到哪儿]" ;;
        esac
        """.trimIndent()
    )

    /**
     * 客机里的 `yg-wine`：把 amd64 的 Wine 装成"底座"，让 Windows 的 exe 能在 arm64 上跑起来。
     *
     * 链路（每一段都是用户态，没有虚拟机）：
     * ```
     * exe/x86_64 PE → Wine（amd64 用户空间）→ Box64 把 x86_64 指令重编译成 arm64 → 本机 CPU
     * ```
     * 所以它能跑，但它不是原生：2D 办公类（WPS、记事本、老版 AutoCAD）能到"用手指点点就走"的程度，
     * 三维建模那类重负载会掉帧。这套脚本不吹，`status` 会把每一段的真实情况摆出来。
     */
    val wine: String get() = unescape(
        """
        #!/bin/sh
        # yg-wine — Wine 底座：setup / status / prefix / run / exec / fetch
        STATE=/usr/local/share/yg-wine
        LOG=/var/log/yg-wine.log
        WINE_ROOT=/opt/wine-amd64
        mkdir -p "§STATE" /var/log 2>/dev/null
        log() { echo "[yg-wine] §*"; echo "[yg-wine] §*" >> "§LOG"; }
        has() { command -v "§1" >/dev/null 2>&1; }

        box64_bin() {
          if has box64; then command -v box64; return 0; fi
          [ -x /usr/local/bin/box64 ] && { echo /usr/local/bin/box64; return 0; }
          return 1
        }

        is_elf() {
          [ -f "§1" ] || return 1
          head -c 4 "§1" 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n' | grep -qi '^7f454c46'
        }

        # amd64 的 wine 主程序：apt 装的在 /usr/lib 或 /usr/bin，手工摊开的在 WINE_ROOT 里。
        wine_elf() {
          for f in /usr/lib/wine/wine64 /usr/lib/x86_64-linux-gnu/wine/wine64 /usr/bin/wine64 \
                   "§WINE_ROOT/usr/lib/wine/wine64" "§WINE_ROOT/usr/lib/x86_64-linux-gnu/wine/wine64" \
                   "§WINE_ROOT/bin/wine64" "§WINE_ROOT/bin/wine"; do
            if is_elf "§f"; then echo "§f"; return 0; fi
          done
          if [ -d "§WINE_ROOT" ]; then
            for f in §(find "§WINE_ROOT" -type f \( -name wine64 -o -name wine \) 2>/dev/null | head -20); do
              if is_elf "§f"; then echo "§f"; return 0; fi
            done
          fi
          return 1
        }

        wine_dllpath() {
          for d in /usr/lib/x86_64-linux-gnu/wine "§WINE_ROOT/usr/lib/x86_64-linux-gnu/wine" \
                   /usr/lib/wine "§WINE_ROOT/usr/lib/wine" "§WINE_ROOT/lib/wine"; do
            if [ -d "§d/x86_64-windows" ] || [ -d "§d/x86_64-unix" ]; then echo "§d"; return 0; fi
          done
          return 1
        }

        # 把 amd64 的库目录挂进 LD_LIBRARY_PATH：box64 认这个变量给 x86_64 的 .so 找路。
        prepare_env() {
          W_ELF="§(wine_elf)" || { log "没有 wine 主程序"; return 3; }
          W_BOX="§(box64_bin)" || { log "没有 box64（应用会把内置引擎拷到 /usr/local/bin/box64）"; return 2; }
          W_DLL="§(wine_dllpath)" || W_DLL=""
          lp=""
          for d in /usr/lib/x86_64-linux-gnu "§WINE_ROOT/usr/lib/x86_64-linux-gnu" \
                   "§WINE_ROOT/lib" "§WINE_ROOT/lib64" "§WINE_ROOT/usr/lib"; do
            [ -d "§d" ] && lp="§lp§d:"
          done
          [ -n "§lp" ] && LD_LIBRARY_PATH="§lp§LD_LIBRARY_PATH"
          export LD_LIBRARY_PATH
          [ -n "§W_DLL" ] && { WINEDLLPATH="§W_DLL"; export WINEDLLPATH; }
          WINEDEBUG="§{WINEDEBUG:--all}"; export WINEDEBUG
          WINEDLLOVERRIDES="§{WINEDLLOVERRIDES:-mscoree,mshtml=}"; export WINEDLLOVERRIDES
          # Box64 这三档是"不崩"和"不慢"之间的折中：大基本块提速、强内存序保兼容。
          BOX64_DYNAREC=1; BOX64_DYNAREC_BIGBLOCK=3; BOX64_DYNAREC_STRONGMEM=1
          BOX64_NOBANNER=1; BOX64_LOG=0
          export BOX64_DYNAREC BOX64_DYNAREC_BIGBLOCK BOX64_DYNAREC_STRONGMEM BOX64_NOBANNER BOX64_LOG
          return 0
        }

        wine_do() {
          prepare_env || return §?
          "§W_BOX" "§W_ELF" "§@"
        }

        mirrors() {
          echo "https://mirrors.aliyun.com/debian"
          echo "https://mirrors.ustc.edu.cn/debian"
          echo "https://mirrors.tuna.tsinghua.edu.cn/debian"
          echo "https://deb.debian.org/debian"
        }

        dl() {
          if has curl; then curl -fsSL --retry 2 --max-time 600 -o "§2" "§1" 2>>"§LOG"
          elif has wget; then wget -q -T 120 -O "§2" "§1" 2>>"§LOG"
          else log "既没有 curl 也没有 wget"; return 127; fi
        }

        # 兜底路：绕过 dpkg 多架构，直接从镜像站 pool 里取 wine64 / libwine 的 deb 摊到 /opt/wine-amd64。
        # 只要本机有 x86_64 的 glibc（Debian/Ubuntu 底座通常有），这条路就能把 wine 立起来。
        fetch_unpack() {
          work=/var/tmp/yg-wine
          mkdir -p "§work"
          has dpkg-deb || { log "没有 dpkg-deb，解不了 deb"; return 4; }
          for m in §(mirrors); do
            log "试镜像：§m"
            dl "§m/pool/main/w/wine/" "§work/index.html" || continue
            [ -s "§work/index.html" ] || continue
            v="§(grep -o 'wine64_[^"<>]*_amd64\.deb' "§work/index.html" \
              | sed 's/^wine64_//; s/_amd64\.deb§//' | sort -uV 2>/dev/null | tail -1)"
            [ -n "§v" ] || v="§(grep -o 'wine64_[^"<>]*_amd64\.deb' "§work/index.html" \
              | sed 's/^wine64_//; s/_amd64\.deb§//' | sort -u | tail -1)"
            [ -n "§v" ] || { log "索引里没有 amd64 的 wine64"; continue; }
            ok=1
            for p in "wine64_§{v}_amd64.deb" "libwine_§{v}_amd64.deb"; do
              dl "§m/pool/main/w/wine/§p" "§work/§p" || { log "取不到 §p"; ok=0; break; }
            done
            [ "§ok" = 1 ] || continue
            for p in "§work/wine64_§{v}_amd64.deb" "§work/libwine_§{v}_amd64.deb"; do
              dpkg-deb -x "§p" "§WINE_ROOT" >>"§LOG" 2>&1 || log "解包失败：§p"
            done
            echo "wine_source=deb:§m" >> "§STATE/status"
            log "已把 wine §v 摊到 §WINE_ROOT"
            return 0
          done
          return 3
        }

        cmd_setup() {
          log "== Wine 底座安装开始 =="
          : > "§STATE/status" 2>/dev/null
          box64_bin >/dev/null || { log "缺 box64，先让应用把内置引擎放进来"; return 2; }
          log "box64：§(box64_bin)"
          if wine_elf >/dev/null; then
            log "已经有 wine：§(wine_elf)"
          else
            if has apt-get; then
              log "开 amd64 多架构，装 wine64:amd64 + libwine:amd64（约 200–400 MB，慢是正常的）"
              dpkg --add-architecture amd64 >/dev/null 2>&1 || log "dpkg 不让加多架构，稍后走兜底"
              DEBIAN_FRONTEND=noninteractive
              export DEBIAN_FRONTEND
              apt-get -o APT::Sandbox::User=root update >>"§LOG" 2>&1 || log "apt update 有告警，继续"
              apt-get -o APT::Sandbox::User=root install -y --no-install-recommends \
                wine64:amd64 libwine:amd64 >>"§LOG" 2>&1 || log "apt 没装上，改直接取包"
            else
              log "这个系统没有 apt：§(. /etc/os-release 2>/dev/null; echo §{PRETTY_NAME:-unknown})"
            fi
            wine_elf >/dev/null || { log "走兜底：直接从镜像站取 amd64 的 wine deb"; fetch_unpack || true; }
          fi
          if ! wine_elf >/dev/null; then
            echo "failed" >> "§STATE/status"
            log "还是没拿到 wine。三条路都堵住时，把 WineHQ 的 amd64 包摊开丢进 §WINE_ROOT 再来一次，status 会认它"
            return 3
          fi
          out="§(wine_do --version 2>&1 | head -3 | tr '\n' ' ')"
          log "验证：§out"
          case "§out" in
            *"error while loading"*|*"cannot open shared object"*|"")
              echo "broken" >> "§STATE/status"
              log "wine 立起来了但跑不动：缺 x86_64 的系统库（libc6 等）。在 Debian/Ubuntu 上让它走多架构那条路最稳"
              return 5 ;;
          esac
          {
            echo "wine=§(wine_elf)"
            echo "box64=§(box64_bin)"
            echo "dllpath=§(wine_dllpath || echo none)"
          } >> "§STATE/status"
          echo "ready" >> "§STATE/status"
          log "== 底座就绪 =="
          return 0
        }

        cmd_status() {
          echo "系统：§(. /etc/os-release 2>/dev/null; echo §{PRETTY_NAME:-unknown})"
          if box64_bin >/dev/null; then echo "box64：§(box64_bin)"; else echo "box64：缺失"; fi
          if wine_elf >/dev/null; then echo "wine：§(wine_elf)"; else echo "wine：未安装"; fi
          if wine_dllpath >/dev/null; then echo "dll：§(wine_dllpath)"; else echo "dll：未找到（wine 的自带 dll 目录）"; fi
          [ -f "§STATE/status" ] && { echo "--- 记录 ---"; cat "§STATE/status"; }
          [ -f "§LOG" ] && { echo "--- 日志尾 ---"; tail -6 "§LOG"; }
        }

        # 每个 Windows 应用一个前缀：相当于它自己的一台 C 盘，注册表互不影响。
        cmd_prefix() {
          d="§{1:-/opt/wine-prefix}"
          prepare_env || return §?
          WINEPREFIX="§d"; export WINEPREFIX
          mkdir -p "§d"
          log "初始化前缀：§d"
          "§W_BOX" "§W_ELF" wineboot -i >>"§LOG" 2>&1 || log "wineboot -i 有报错（前缀也可能可用）"
          "§W_BOX" "§W_ELF" wineboot -u >>"§LOG" 2>&1 || true
          # 面板里最常见的两件事：字号和中文。设不上不影响跑。
          "§W_BOX" "§W_ELF" reg add 'HKCU\Control Panel\Desktop' /v LogPixels /t REG_DWORD /d 120 /f >>"§LOG" 2>&1 || true
          log "前缀完成：§d"
        }

        cmd_run() {
          d="§{1:-/opt/wine-prefix}"
          shift 2>/dev/null || true
          exe="§1"
          shift 2>/dev/null || true
          prepare_env || return §?
          WINEPREFIX="§d"; export WINEPREFIX
          [ -z "§exe" ] && { log "没给 exe：yg-wine run <前缀> <exe>"; return 2; }
          log "启动：§exe"
          "§W_BOX" "§W_ELF" "§exe" "§@"
        }

        case "§1" in
          setup)  shift; cmd_setup "§@" ;;
          status) cmd_status ;;
          prefix) shift; cmd_prefix "§@" ;;
          run)    shift; cmd_run "§@" ;;
          exec)   shift; wine_do "§@" ;;
          fetch)  fetch_unpack ;;
          *) echo "用法: yg-wine setup | status | prefix <目录> | run <前缀> <exe> [参数] | exec <wine参数> | fetch" ;;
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

        # 装个包，按发行版分派。早先这里写死了 apk，Ubuntu / Debian / Arch / Fedora
        # 上 `yg ping` 第一句就是"装不上 curl，检查网络"——明明网是通的，只是没有 apk。
        pkg_install_quiet() {
          if command -v apk >/dev/null 2>&1; then apk add -q --no-cache "$@" >/dev/null 2>&1 && return 0
          elif command -v apt-get >/dev/null 2>&1; then DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "$@" >/dev/null 2>&1 && return 0
          elif command -v pacman >/dev/null 2>&1; then pacman -S --noconfirm --needed "$@" >/dev/null 2>&1 && return 0
          elif command -v dnf >/dev/null 2>&1; then dnf install -y "$@" >/dev/null 2>&1 && return 0
          elif command -v zypper >/dev/null 2>&1; then zypper --non-interactive install -y "$@" >/dev/null 2>&1 && return 0
          fi
          return 1
        }

        need_curl() {
          command -v curl >/dev/null 2>&1 && return 0
          echo "首次使用，先装 curl…" >&2
          pkg_install_quiet curl || { echo "装不上 curl：看「系统」页的体检，或先手动装 curl" >&2; exit 3; }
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
          yg turbo              开编译加速（全核并行 + ccache 放内存）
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
          turbo)
            # 编译类负载可以做到比真机快：真机是「几核 + 一块 SSD」，这里是「手机全部核心 + 内存盘」。
            # /dev/shm 在 Android 上是 tmpfs，ccache 放进去等于每次命中都从内存取。
            n=§(nproc 2>/dev/null || echo 4)
            mkdir -p /dev/shm/ccache 2>/dev/null
            if command -v ccache >/dev/null 2>&1; then :; else
              pkg_install_quiet ccache || true
            fi
            cat > /etc/profile.d/yg-turbo.sh <<EOF2
        export MAKEFLAGS="-j§n"
        export CMAKE_BUILD_PARALLEL_LEVEL=§n
        export CCACHE_DIR=/dev/shm/ccache
        export CCACHE_MAXSIZE=2G
        export CCACHE_COMPRESS=1
        export RUSTC_WRAPPER=ccache
        EOF2
            echo "已写入 /etc/profile.d/yg-turbo.sh：-j§n，ccache 落在 /dev/shm（内存盘）"
            echo "新开的终端自动生效；当前终端执行：. /etc/profile.d/yg-turbo.sh"
            command -v ccache >/dev/null 2>&1 && echo "ccache $(ccache --version | head -1 | awk '{print §2}')" || echo "ccache 没装上（不影响 -j 并行）"
            ;;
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
