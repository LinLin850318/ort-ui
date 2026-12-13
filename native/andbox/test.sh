#!/bin/sh
# andbox 自检：建一个假盒子根，跑一个只有 /system/bin 下才存在的静态程序。
set -e
cd "$(dirname "$0")/../.."
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
gcc -O2 -o /tmp/andbox-test-run native/andbox/box.c
mkdir -p "$root/system/bin"
cat > /tmp/andbox-hi.c <<'C'
#include <stdio.h>
int main(void){ puts("HELLO-FROM-GUEST"); return 0; }
C
gcc -static -O2 -o "$root/system/bin/hello" /tmp/andbox-hi.c
out=$(/tmp/andbox-test-run "$root" /system/bin/hello)
[ "$out" = "HELLO-FROM-GUEST" ] || { echo "失败：$out"; exit 1; }
echo "andbox 路径改写 OK"
