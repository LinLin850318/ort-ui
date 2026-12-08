# 在别的设备上构建

## 需要

- JDK 17
- Android SDK：platform `android-37.1`、build-tools `37.0.0`
  （`sdkmanager "platforms;android-37.1" "build-tools;37.0.0"`）
- 项目自带的 Gradle wrapper（`./gradlew`）

## 直接打包（仓库里已有 QEMU）

```bash
git clone <repo> ort-ui && cd ort-ui
./gradlew :app:assembleRelease        # arm64-v8a，已签名 release APK
./gradlew :app:assembleEmulator       # x86_64 测试变体（模拟器）
./gradlew :app:assembleEmulatorAndroidTest
./gradlew :app:test                  # JVM 单元测试（RFB / plist / QEMU 参数）
node scripts/qemu/test-webvnc.js      # WebView JS RFB 客户端的无浏览器测试
```

`testBuildType = "emulator"`，所以 instrumentation test APK 只随 `emulator`
变体构建；`emulator` 变体的包名带 `.emulator` 后缀，避免与正式包冲突。

QEMU 二进制在 `third_party/qemu/` 里，构建时由 `app/build.gradle.kts`
直接引入；不需要联网，也不需要 NDK。

## QEMU 目录缺失时

`build/qemu-dist/` 会作为后备来源：

```bash
python3 scripts/qemu/prepare-qemu-dist.py --abi arm64-v8a
./gradlew :app:assembleRelease
```

或在有网络的机器上重新生成 `third_party/qemu/`：

```bash
tools/fetch-qemu.sh arm64-v8a
tools/fetch-qemu.sh x86_64
```

## 验证 APK

```bash
python3 scripts/qemu/verify-apk.py app/build/outputs/apk/release/*.apk --abi arm64-v8a
```

## 大文件

`third_party/qemu` 里最大的文件是 edk2 aarch64 固件（约 67 MB），低于
GitHub 的 100 MB 单文件限制，因此没有使用 LFS，也没有拆分。如果将来某个
文件超过 90 MB，用 `git lfs` 或在 `docs/qemu-integration.md` 记录拆分方式，
不要静默删除。
