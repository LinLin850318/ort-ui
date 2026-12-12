# ORT-UI 1.4.0（versionCode 10）

## iOS 走真实网卡

- 新增 `DeviceNetwork`：用 `ConnectivityManager` 枚举宿主真实接口（wlan0 / rmnet_data* / eth0 / tun），每条带接口名、IPv4、DNS、是否计费。
- 选中一条即 `bindProcessToNetwork`：决定的是**本进程所有 socket 的出口**，而 iDroid 的 guest 与本应用同进程、同网络命名空间，所以选 Wi-Fi，iOS 就从 wlan0 出去；选移动数据，就从 rmnet 出去。这不是模拟，用的是 Android 自己的路由，NAT 由系统完成。
- `GuestNetwork.host()` 改为优先读 `boundNetworkForProcess`：绑了 Wi-Fi 就用 Wi-Fi 的 DNS，保证解析与出口一致。
- 页面「网络」区列出真实接口，点一行切过去；「回到系统默认网络」解除绑定。

## 蓝牙 / NFC / 热点

- **不可透传**，也没有假装：iOS 的蓝牙走 `bluetoothd` 的 HCI 端点，NFC 走 NCI 控制器，两者都是 Darwin 驱动层的东西，不是 socket 能转的；Android 侧也不给第三方应用裸 HCI 句柄。页面的「能力」里直接标成"不可透传（guest 无对应驱动）"。
- 热点：guest 跟随宿主已有的连接（Wi-Fi 或移动数据），但**不能自己开热点**——宿主侧的 AP 模式由系统管理，应用无法替它开启。

## 与上一版的关系

- 1.3.0 的共享网卡（回环代理 + SystemConfiguration 以太网服务）仍在：它解决的是"configd 找不到网络服务"；这一版解决的是"出口到底走哪张网卡"。两者互补，可同时使用。

## 测试与构建

- 全量单测通过，`assembleRelease` 通过，签名证书未变（同 DN 同 SHA-256）。