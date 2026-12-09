#!/usr/bin/env bash
# android-emulator-runner 的 script 逐行执行，多行 shell 命令（\ 续行、for 循环）会被拆坏。
# 因此把 x86_64 模拟器上的安装、instrumentation 与证据收集放在这个脚本里。
set -euo pipefail

APK_DIR=app/build/outputs/apk
adb install -r "$APK_DIR/emulator/app-emulator.apk"
adb install -r "$APK_DIR/androidTest/emulator/app-emulator-androidTest.apk"

mkdir -p /tmp/alpine
curl -sL -o /tmp/alpine/vmlinuz-lts https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/x86_64/netboot/vmlinuz-lts
curl -sL -o /tmp/alpine/initramfs-lts https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/x86_64/netboot/initramfs-lts
adb shell mkdir -p /sdcard/Android/data/com.ortui.vm.emulator/files/alpine
adb push /tmp/alpine/vmlinuz-lts /tmp/alpine/initramfs-lts /sdcard/Android/data/com.ortui.vm.emulator/files/alpine/

adb shell am instrument -w -r \
  -e class com.ortui.qemu.QemuVersionTest \
  com.ortui.vm.emulator.test/androidx.test.runner.AndroidJUnitRunner | tee instrumentation.txt
if grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' instrumentation.txt; then
  echo "instrumentation failed"
  exit 1
fi
adb logcat -d -s QemuVersionTest QemuRuntime | tee qemu-logcat.txt
grep -q 'QEMU emulator version' qemu-logcat.txt

echo "--- VNC smoke tests (best effort) ---"
adb shell am instrument -w -r \
  -e class com.ortui.qemu.QemuVncSmokeTest,com.ortui.qemu.QemuLinuxSmokeTest \
  com.ortui.vm.emulator.test/androidx.test.runner.AndroidJUnitRunner | tee instrumentation-vnc.txt || true
adb logcat -d -s QemuVncSmokeTest QemuLinuxSmokeTest | tee vnc-logcat.txt || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/vnc-smoke.png vnc-smoke.png || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/linux-vnc.png linux-vnc.png || true
ls -l vnc-smoke.png linux-vnc.png || true

echo "--- WebView display paths (must render a non-black frame) ---"
adb shell am instrument -w -r \
  -e class com.ortui.qemu.VncWebViewSmokeTest \
  com.ortui.vm.emulator.test/androidx.test.runner.AndroidJUnitRunner | tee instrumentation-webview.txt
adb logcat -d -s VncWebViewSmokeTest | tee webview-logcat.txt || true
adb logcat -d -b crash | tee webview-crash.txt || true
if grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' instrumentation-webview.txt; then
  echo "WebView display path verification failed"
  exit 1
fi
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/webvnc-canvas.png webvnc-canvas.png || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/novnc-canvas.png novnc-canvas.png || true
ls -l webvnc-canvas.png novnc-canvas.png || true

echo "--- app startup self check ---"
adb shell am start -W -n com.ortui.vm.emulator/com.ortui.ui.MainActivity
for i in $(seq 1 12); do
  if adb logcat -d -s QemuSelfCheck | grep -q 'QEMU self check'; then break; fi
  sleep 5
done
adb logcat -d -s QemuSelfCheck | tee qemu-selfcheck-logcat.txt
grep -q 'QEMU self check' qemu-selfcheck-logcat.txt
adb exec-out screencap -p > qemu-selfcheck-home.png
ls -l qemu-selfcheck-home.png
