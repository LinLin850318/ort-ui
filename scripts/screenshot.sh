#!/usr/bin/env bash
# 在 android-emulator-runner 启动的模拟器里安装 release APK 并截取主界面。
# 必须写成脚本：action 的 script 是逐行执行的，每行一个 shell，变量不会跨行保留。
set -euo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
APK=$(ls "$ROOT"/app/build/outputs/apk/release/*.apk | head -n 1)
echo "APK=$APK"
test -f "$APK"

adb install -r "$APK"
adb shell input keyevent KEYCODE_WAKEUP || true
adb shell am start -W -n com.ortui.vm/com.ortui.ui.MainActivity
sleep 20
adb exec-out screencap -p > "$ROOT/screenshot.png"
ls -l "$ROOT/screenshot.png"
