#!/usr/bin/env bash
# Fetch the Termux QEMU runtime into third_party/qemu/<abi>.
#
#   tools/fetch-qemu.sh [abi]     abi: arm64-v8a (default) or x86_64
#
# Needs python3, dpkg-deb, readelf and network access. Files are never
# committed automatically; review the manifest and commit them yourself.
set -euo pipefail
cd "$(dirname "$0")/.."

ABI="${1:-arm64-v8a}"
OUT="third_party/qemu/$ABI"

python3 scripts/qemu/prepare-qemu-dist.py --abi "$ABI" --out "$OUT" --cache build/qemu-cache

cp "$OUT/assets/qemu/LICENSE/COPYING" third_party/qemu/COPYING
cp "$OUT/assets/qemu/LICENSE/SOURCE-OFFER.txt" third_party/qemu/SOURCE-OFFER.txt

echo "third_party/qemu/$ABI ready"
du -sh "$OUT"
