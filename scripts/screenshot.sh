#!/usr/bin/env bash
# 在 android-emulator-runner 启动的模拟器里安装 release APK，按底部导航截取各页面。
# 必须写成脚本：action 的 script 是逐行执行的，每行一个 shell，变量不会跨行保留。
set -euo pipefail

ROOT="${GITHUB_WORKSPACE:-$(pwd)}"
APK=$(ls "$ROOT"/app/build/outputs/apk/emulator/*.apk | head -n 1)
echo "APK=$APK"
test -f "$APK"

adb install -r "$APK"
adb shell input keyevent KEYCODE_WAKEUP || true
# 默认 AVD 只有 320x640，先放大到常见手机分辨率，截图才能看清文字。
adb shell wm size 1080x1920
adb shell wm density 420
adb shell am start -W -n com.ortui.vm.emulator/com.ortui.ui.MainActivity
sleep 20

OUT="$ROOT/docs/screenshots"
mkdir -p "$OUT"
shot() {
  adb exec-out screencap -p > "$OUT/$1.png"
  echo "saved $1.png"
}

shot 01-device
adb shell input tap 324 1800 && sleep 5 && shot 02-library
adb shell input tap 540 1800 && sleep 5 && shot 03-import
adb shell input tap 756 1800 && sleep 5 && shot 04-support

ls -l "$OUT"
