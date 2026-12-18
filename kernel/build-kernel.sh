#!/usr/bin/env bash
# 用一份内核源码 + 片段编出 ORT-UI 用的内核。用法：
#   kernel/build-kernel.sh <内核源码目录> android|linux [输出目录]
# 交叉工具链沿用 AOSP/NDK 的 clang，不额外下载。
set -euo pipefail

SRC="${1:?内核源码目录}"; PROFILE="${2:?android|linux}"; OUT="${3:-$PWD/out-kernel}"
HERE="$(cd "$(dirname "$0")" && pwd)"
CROSS="${CROSS_COMPILE:-aarch64-linux-gnu-}"
CLANG="${CLANG:-clang}"

case "$PROFILE" in
  android) DEFCONFIG=gki_defconfig ; FRAG="$HERE/fragments/android-guest.config" ;;
  linux)   DEFCONFIG=defconfig    ; FRAG="$HERE/fragments/linux-guest.config" ;;
  *) echo "未知 profile: $PROFILE" >&2; exit 2 ;;
esac

mkdir -p "$OUT"
pushd "$SRC" >/dev/null
make O="$OUT" ARCH=arm64 "$DEFCONFIG"
python3 "$HERE/merge_config.py" --base "$OUT/.config" --out "$OUT/.config.merged" "$FRAG"
mv "$OUT/.config.merged" "$OUT/.config"
# 依赖不满足的符号会在这里被静默清掉，所以编完要看一遍 .config 与片段差异。
make O="$OUT" ARCH=arm64 olddefconfig
make O="$OUT" ARCH=arm64 -j"$(nproc)" CC="$CLANG" LLVM=1 CROSS_COMPILE="$CROSS" \
     Image.gz modules_prepare
popd >/dev/null
echo "内核镜像: $OUT/arch/arm64/boot/Image.gz"
