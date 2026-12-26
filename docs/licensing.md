# 许可划分

| 范围 | 许可 |
| --- | --- |
| `app/`（Kotlin / Compose 界面与运行时封装） | AGPL-3.0-or-later |
| `jniLibs/arm64-v8a/libproot.so`（预编译 PRoot） | GPL-2.0-or-later，见 `NOTICE.md` |
| `jniLibs/arm64-v8a/libbox64.so`（预编译 Box64） | MIT，见 `NOTICE.md` |
| `assets/native/alpine-minirootfs.tgz`（Ubuntu 24.04 amd64 桌面最小集，文件名沿用） | 各软件包各自许可，镜像内 `/usr/share/doc/*/copyright` |
| Maven 依赖（COUI-Kit、AndroidX、Coroutines） | 各自发行说明 |

各部分以源文件首行 SPDX 标识为准。仓库不包含签名密钥、口令或平台令牌。
