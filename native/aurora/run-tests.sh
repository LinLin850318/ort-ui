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
