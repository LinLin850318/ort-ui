#!/bin/sh
# Aurora 回归：软件 2D/3D、GPU(GLES3+GLSL) 对比、virgl-lite 解码、RFB 帧一致性。
set -e
cd "$(dirname "$0")"
CC=${CC:-cc}
$CC -O2 -Wall -I. -o /tmp/a3d_test a3d.c aurora.c agl.c agsl.c test_a3d.c -lm -lEGL -lGLESv2
/tmp/a3d_test
$CC -O2 -Wall -I. -o /tmp/agsl_test a3d.c aurora.c agsl.c test_agsl.c -lm
/tmp/agsl_test
$CC -O2 -Wall -I. -o /tmp/aurora_demo aurora.c demo.c -lm
/tmp/aurora_demo --ppm /tmp/aurora.ppm
echo "aurora 2d checksum: $(tail -c 0 /dev/null; /tmp/aurora_demo --ppm /tmp/aurora.ppm | tail -1)"

# ---- Venus 客机回归：浮点标量（汇编直接验指令编码）+ 编译器生成的浮点 C 程序 ----
echo "--- venus fp ---"
VCC=${VCC:-/home/user/android-sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang}
HCC=${HCC:-cc}
$HCC -O2 -Wall -I. -I../venus -o /tmp/venus_host ../venus/venus.c a3d.c aurora.c agl.c agsl.c -lm -lEGL -lGLESv2
$VCC -c -o /tmp/fp_test.o ../venus/test_fp.S
$VCC -nostdlib -static -Wl,-Ttext=0x400000 -Wl,-e,_start -o /tmp/fp_test.elf /tmp/fp_test.o
FP_OUT=$(/tmp/venus_host /tmp/fp_test.elf 2>/dev/null)
echo "fp asm: $FP_OUT"
[ "$FP_OUT" = "5225OK" ] || { echo "浮点汇编用例失败：期望 5225OK"; exit 1; }
$VCC -O2 -ffreestanding -nostdlib -static -fno-builtin -Wl,-Ttext=0x400000 -Wl,-e,_start \
     -o /tmp/fp_c.elf ../venus/test_fp.c
FP_C=$(/tmp/venus_host /tmp/fp_c.elf 2>/dev/null)
echo "fp c:   $FP_C"
[ "$FP_C" = "55512" ] || { echo "浮点 C 用例失败：期望 55512"; exit 1; }
