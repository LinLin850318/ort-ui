#!/usr/bin/env bash
# 按 GKI 版本编 ortui_split.ko。
#   native/ortui_split/build-gki.sh 14 <内核源码> [输出目录]
# 版本表在 gki/versions.json：14→6.1、15→6.6、16→6.12、17→6.12、18(beta)→6.18。
# 17/18 的树以 AOSP 实际分支为准，脚本只做版本校验与提示。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ANDROID="${1:?android 版本，如 14}"; KDIR="${2:?内核源码目录}"; OUT="${3:-$HERE/out-$ANDROID}"

python3 - "$ANDROID" "$HERE/gki/versions.json" <<'PY'
import json,sys
v=json.load(open(sys.argv[2])); a=sys.argv[1]
if a not in v: sys.exit(f"没有 Android {a} 的 GKI 映射，见 gki/versions.json")
e=v[a]; print(f"Android {a} -> kernel {e['kernel']} ({e['branch']})" + (" BETA" if e.get('beta') else ""))
PY

if [ ! -f "$KDIR/Makefile" ]; then echo "不是内核源码目录: $KDIR" >&2; exit 2; fi
KV=$(make -s -C "$KDIR" kernelversion)
echo "源码版本: $KV"

# GKI 的 Module.symvers 必须来自同一棵树，否则 insmod 报 unknown symbol / 版本魔术不符。
if [ ! -f "$KDIR/Module.symvers" ]; then
  echo "警告：$KDIR 里没有 Module.symvers，先完整编一次内核再编模块" >&2
fi

mkdir -p "$OUT"
make -C "$KDIR" M="$HERE" ARCH=arm64 LLVM=1 \
     CROSS_COMPILE=aarch64-linux-gnu- \
     MO="$OUT" modules
cp "$HERE/ortui_split.ko" "$OUT/" 2>/dev/null || true
echo "模块: $OUT/ortui_split.ko"
modinfo "$OUT/ortui_split.ko" | sed -n '1,6p' || true
