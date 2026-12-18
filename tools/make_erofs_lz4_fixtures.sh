#!/bin/sh
# 生成 app/src/test/resources 里那几张真实 lz4 压缩 EROFS 夹具。
#
# 为什么要有这个脚本：压缩簇的索引格式（4 字节/2 字节紧凑组、big pcluster、
# 0padding、老式 8 字节索引）没法凭空编造，只能拿真正的 mkfs.erofs 产出物当样本。
# 本机原本没有 erofs-utils，也没有对应的 deb 包，所以从源码编译：
#
#   curl -L -o erofs.tar.gz https://github.com/erofs/erofs-utils/archive/refs/tags/v1.8.2.tar.gz
#   tar xzf erofs.tar.gz && cd erofs-utils-1.8.2
#   ./autogen.sh
#   ./configure --without-selinux --without-uuid --disable-fuse --enable-lz4
#   make -j2
#
# 夹具内容：/system/build.prop（28 KB 文本）、/system/large.txt（144 KB 文本，
# 会被切成 36 个逻辑簇，正好覆盖 4 字节段 + 2 字节紧凑段）、
# /vendor/etc/hdfconfig/hdf_devices.hcb（300 字节）。
set -e
MKFS=${MKFS:-/tmp/erofs-utils-1.8.2/mkfs/mkfs.erofs}
OUT=app/src/test/resources
SRC=$(mktemp -d)
mkdir -p "$SRC/system" "$SRC/vendor/etc/hdfconfig"
python3 - "$SRC" <<'PY'
import sys, os
root = sys.argv[1]
lines = ["ro.build.version.release=14", "ro.build.version.sdk=34", "ro.product.device=ortui"]
for i in range(400):
    lines.append("ro.ort.long.prop.%d=value-%d-%s" % (i, i, "x" * 40))
open(os.path.join(root, "system/build.prop"), "w").write("\n".join(lines) + "\n")
open(os.path.join(root, "system/large.txt"), "w").write("line of text for compression test 0\n" * 4000)
open(os.path.join(root, "vendor/etc/hdfconfig/hdf_devices.hcb"), "w").write("hcb" * 100)
PY

# 16 KB 物理压缩簇（big pcluster）+ 4 KB 逻辑簇：erofs-lz4.img
"$MKFS" -zlz4 -b 4096 -C 16384 "$OUT/erofs-lz4.img" "$SRC" >/dev/null
# 1 块物理压缩簇：erofs-lz4-1blk.img
"$MKFS" -zlz4 "$OUT/erofs-lz4-1blk.img" "$SRC" >/dev/null
# 老式 8 字节索引、无 0padding（尾部补零）：erofs-lz4-legacy.img
"$MKFS" -zlz4 -Elegacy-compress "$OUT/erofs-lz4-legacy.img" "$SRC" >/dev/null
# fragments：小文件被整体塞进 packed inode，用来验证"明确报错而不是读脏数据"
"$MKFS" -zlz4 -Efragments "$OUT/erofs-fragments.img" "$SRC" >/dev/null

rm -rf "$SRC"
ls -l "$OUT"/erofs-*.img
