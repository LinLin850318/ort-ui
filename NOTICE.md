# NOTICE

来源与授权披露集中在这里，界面里不出现第三方名称。

## 本项目

- 名称：YouGuest（包名 `com.ortui.vm`）
- 公开仓库：<https://github.com/LinLin850318/ort-ui> ｜ <https://gitee.com/Xie-2010/ort-ui>
- 自有代码：**AGPL-3.0-or-later**（`LICENSE`）
- 仓库不含签名密钥与口令（`MoYun.jks`、`local.properties` 不入库）

## 随包分发的第三方组件

### PRoot 5.5.0（`app/src/main/jniLibs/arm64-v8a/libproot.so`）

- 许可：**GPL-2.0-or-later**
- 静态构建来源：<https://github.com/ysdragon/proot-static>（release `v5.5.0`，资产 `proot-aarch64-static`，1,003,568 字节）
- 上游：<https://proot.gitlab.io/proot/>
- 分发方式：作为独立可执行文件随 APK 分发（AGPL 应用调用 GPL 独立程序，不构成派生作品合并）；其完整对应源码可从上述来源取得。

### Alpine Linux 3.20.3 minirootfs（`app/src/main/assets/native/alpine-minirootfs.tgz`）

- 来源：<https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/aarch64/alpine-minirootfs-3.20.3-aarch64.tar.gz>
- 许可：Alpine 各软件包各自许可（以 MIT / GPL / BSD 为主），镜像内 `/usr/share/licenses` 可查
- 分发方式：原样打包，首次安装时解到应用私有目录，不改动其中任何文件

### 其他依赖（Maven）

COUI-Kit 17.0.0、AndroidX Core / Activity-Compose、Kotlin Coroutines。许可见各自发行说明。

## 参考与来源

### AndVM（andvm.cn）

- 许可：仓库所有者声明已获 AndVM 开发者授权，可参考其方案做二次修改与分发；该声明由所有者负责。
- 实际使用：**只参考方案，不含任何 AndVM 二进制、dex、assets、overlay APK 或反编译产物。**
- 未沿用其容器运行时（andbox / gfxstream / HIDL 绑定特定 Android 版本 ABI）：本应用不用容器方案，走 PRoot 路径重映射。

### iDroid

- 参考其"前端 + 运行时分层"的产品形态与宿主能力开放方式；不含其代码或二进制。

## 已移除的旧实现

早期版本曾内置 QEMU（TCG，x86_64 / aarch64 两种客机）与 noVNC，用于导入并启动整机镜像。该路线在无 KVM 的手机上开销过高（每指令翻译 + VNC 编码），已整条移除，相关二进制与外壳代码不在本仓库中。历史可在 git 历史与分支 `pre-pc-only` 中查到。
