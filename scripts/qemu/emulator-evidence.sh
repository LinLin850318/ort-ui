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
  -e class com.ortui.qemu.QemuVersionTest,com.ortui.qemu.PageSizeTest \
  com.ortui.vm.emulator.test/androidx.test.runner.AndroidJUnitRunner | tee instrumentation.txt
if grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' instrumentation.txt; then
  echo "instrumentation failed"
  exit 1
fi
adb logcat -d -s QemuVersionTest PageSizeTest QemuRuntime | tee qemu-logcat.txt
grep -q 'QEMU emulator version' qemu-logcat.txt

echo "--- VNC smoke tests (best effort) ---"
adb shell am instrument -w -r \
  -e class com.ortui.qemu.QemuVncSmokeTest,com.ortui.qemu.QemuLinuxSmokeTest,com.ortui.qemu.QemuIsoSmokeTest \
  com.ortui.vm.emulator.test/androidx.test.runner.AndroidJUnitRunner | tee instrumentation-vnc.txt || true
adb logcat -d -s QemuVncSmokeTest QemuLinuxSmokeTest QemuIsoSmokeTest | tee vnc-logcat.txt || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/vnc-smoke.png vnc-smoke.png || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/linux-vnc.png linux-vnc.png || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/iso-smoke.png iso-smoke.png || true
ls -l vnc-smoke.png linux-vnc.png iso-smoke.png || true

echo "--- PC / Windows pipeline (ISO mount, disk create, VHD convert, VNC) ---"
python3 scripts/qemu/make-pc-test-iso.py /tmp/pc.iso
python3 scripts/qemu/make-pc-test-iso.py /tmp/win.iso --windows --label WIN11
# The app reads the ISOs from its own files dir; adb-pushed files in the
# external Android/data dir are not reliably visible to the app on API 31+, so
# push through /data/local/tmp + run-as (the emulator variant is debuggable).
adb push /tmp/pc.iso /data/local/tmp/pc.iso
adb push /tmp/win.iso /data/local/tmp/win.iso
adb shell run-as com.ortui.vm.emulator mkdir -p files/pc
adb shell run-as com.ortui.vm.emulator cp /data/local/tmp/pc.iso files/pc/pc.iso
adb shell run-as com.ortui.vm.emulator cp /data/local/tmp/win.iso files/pc/win.iso
adb shell rm -f /data/local/tmp/pc.iso /data/local/tmp/win.iso
adb shell am instrument -w -r \
  -e class com.ortui.qemu.QemuPcPipelineTest \
  com.ortui.vm.emulator.test/androidx.test.runner.AndroidJUnitRunner | tee instrumentation-pc.txt
if grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|AssumptionViolatedException' instrumentation-pc.txt; then
  echo "PC pipeline instrumentation failed or was skipped"
  exit 1
fi
adb logcat -d -s QemuPcPipelineTest | tee pc-logcat.txt || true
adb pull /sdcard/Android/data/com.ortui.vm.emulator/files/pc-vnc.png pc-vnc.png || true
ls -l pc-vnc.png || true

# VncWebViewSmokeTest is intentionally not run here: WebView's renderer process
# crashes on the TCG CI emulator even for a trivial data: page (see
# docs/qemu-integration.md). Run it on a real device instead.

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
