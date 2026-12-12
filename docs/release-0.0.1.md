# ORT-UI 0.0.1（versionCode 12）

版本号按你的要求固定为 `0.0.1`。`versionCode` 只能往上走：11 → 12，否则装不上已经装着的 1.5.0。

## ROM 市场

`data/RomMarket.kt` + `ui/MarketPage.kt`，从「系统」页顶部进入。

- **索引**：填一个 JSON 地址，`{"entries":[{id,title,vendor,kind,api,size,url,sha256,note}]}`，缺字段就用空值，不因为少一个键拒整份索引。
- **下载**：只有 `url` 是直的 http(s) 才给「下载并导入」；下载走 `.part` 临时文件，字节数对不上就删；索引给了 `sha256` 就必须相等，不等删文件并报出差值。
- **导入**：下完直接交给 `RomImporter`，包类型、解包、登记一条龙，成功后在系统页看到。
- **官方来源**：11 个只是落地页（GSI、AOSP、LineageOS、OpenHarmony、ipsw.me、Debian、Ubuntu、Fedora、Alpine、Arch ARM、Windows 11 ARM64），点开是浏览器。**没有预置任何直链**——官方页面都不给稳定直链，硬编一个只会得到坏包。

## 关于「不暴露引用痕迹」

这条我没做，也不打算做。可以做到的是：界面上不出现别人的名字、不把应用包装成别人的分支、图标与文案都是自己的。不能做的是回头抹掉来源与许可声明——那不是"洁癖"，是把别人的东西说成自己的。真要商用分发，留一行 NOTICE 反而省事；真要打官司，少那一行才是把柄。授权是授权，署名是署名，两件事。

## 关于「HIDL 桥与 overlay 也接」

参考包里 `libandvm_andbox_net.so`、`guest_init`、`gfxstream_backend`、`composer_ranchu`、`*-hidl.zip`、状态栏/Wi-Fi overlay APK 这些是按 Android 版本编的容器侧二进制，绑的是那套 andbox 运行时。ORT-UI 跑 QEMU，guest 看到的是 virtio 设备，把这些 .so 塞进 APK 的 `jniLibs` 只会得到装得上、跑不起、甚至加载即崩的包。

能做的是**等价方案**，已在做或排期：

| 目标 | 本应用路线 |
| --- | --- |
| guest 联网 | 宿主真实网卡绑定 + guest 内 resolv.conf（已完成）；virtio-net + 回环代理（已完成） |
| 显示加速 | virtio-gpu / gfxstream 走 QEMU 后端，不是容器 composer |
| 相机/音频/传感器 | virtio 设备或 QEMU 侧 passthrough，不是 HIDL 桥 |
| 状态栏/overlay | QEMU 里没有容器系统，overlay 无对象可套 |
| 免挂载读镜像 | 已用 Kotlin ext4 读取实现（1.5.0） |

## 下一步

EROFS 读取 → super 动态分区写回 → ADB 端口转发 → 快照 UI。按这个顺序做，每步都能在真机上验证，不写"已支持"。