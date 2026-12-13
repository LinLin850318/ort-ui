#!/usr/bin/env bash
# 在电脑上跑：native/ortui_split/collect-device-info.sh   （需要 adb 连上设备）
# 产出 out-device/：内核版本、能否读配置、页大小、SoC、已加载模块、GKI 判定。
set -euo pipefail
OUT="${1:-out-device}"
mkdir -p "$OUT"
adb shell 'cat /proc/version' > "$OUT/version.txt"
adb shell 'uname -a' >> "$OUT/version.txt"
adb shell 'getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.soc.model; getprop ro.product.board' > "$OUT/build.txt" || true
adb shell 'getconf PAGE_SIZE' > "$OUT/page_size.txt" 2>/dev/null || true
# 配置：GKI 一般有 /proc/config.gz；没有就退回 /boot/config-*
adb shell 'if [ -r /proc/config.gz ]; then zcat /proc/config.gz; elif [ -r /boot/config-$(uname -r) ]; then cat /boot/config-$(uname -r); fi' > "$OUT/kernel.config" || true
adb shell 'cat /proc/modules | head -50' > "$OUT/modules.txt" || true
VER=$(head -1 "$OUT/version.txt")
echo "内核: $VER"
if grep -q 'android14-6.1' "$OUT/version.txt" 2>/dev/null; then echo "GKI: Android 14 (6.1)"; fi
if grep -q 'android15-6.6' "$OUT/version.txt" 2>/dev/null; then echo "GKI: Android 15 (6.6)"; fi
echo "产物在 $OUT/：version.txt build.txt page_size.txt kernel.config modules.txt"
