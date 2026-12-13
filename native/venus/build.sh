#!/bin/sh
# 交叉编译 arm64 版进 APK；宿主 x86_64 版用于本机跑测试客机。
set -e
NDK=${NDK:-/home/user/android-sdk/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin}
APK=../../app/src/main/jniLibs/arm64-v8a
$NDK/aarch64-linux-android31-clang -O2 -Wall -static -o "$APK/libvenus.so" venus.c
gcc -O2 -Wall -o /tmp/venus venus.c
