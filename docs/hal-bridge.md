# 客机 HAL 桥（virtio-serial 等价重写）

不走「新增 QEMU 设备模型」那条路：QEMU 已经是预编译产物，加 virtio-snd / virtio-camera
需要重编引擎并给客机内核加驱动，链路上任何一环缺失就整条不通。这里改用 **QEMU 自带的
virtio-serial**（`virtserialport`）做传输，宿主侧由应用实现 Android 的音频、相机、传感器，
客机侧按同一份 ABI 读写 `/dev/virtio-ports/ortui-hal-*`。

## 命令行接线

```
-device virtio-serial-pci,id=virtserial0
-chardev socket,id=hal0,path=<files>/hal/<vm>/control.sock,server=off
-device virtserialport,id=vport0,chardev=hal0,name=ortui-hal-control
...（audio-out / audio-in / camera / sensors 各一条）
```

`server=off` 表示 QEMU 作为客户端连应用开的 unix socket；应用先 `start()` 再启动 QEMU，
所以不会出现「socket 不存在导致 QEMU 退出」。

## 帧格式（v1，大端）

| 偏移 | 长度 | 字段 |
| --- | --- | --- |
| 0 | 4 | magic `OHAL` |
| 4 | 1 | version = 1 |
| 5 | 1 | channel：0 control / 1 audio-out / 2 audio-in / 3 camera / 4 sensors |
| 6 | 1 | type：1 HELLO / 2 CAPS / 3 PCM / 4 JPEG / 5 CAMERA_REQUEST / 6 SENSOR / 7 PING / 8 PONG / 9 ERROR / 10 BYE |
| 7 | 1 | flags，保留 0 |
| 8 | 4 | payload 长度，上限 4 MiB |
| 12 | 4 | seq |

传感器 payload：8 个 float（accel xyz、gyro xyz、lux、proximity）+ 8 字节纳秒时间戳，小端。

## 宿主侧已实现

- `HalBridge`：每条通道一个 `LocalServerSocket`，客机连上后发 HELLO + caps。
- audio-out：48 kHz / 双声道 / 16 bit，AudioTrack 流式播放。
- audio-in：AudioRecord 48 kHz 单声道，20 ms 一帧回送（需 `RECORD_AUDIO`）。
- sensors：加速度、陀螺、光感、距离，50 Hz 推送（需系统有 SensorManager）。
- camera：客机发 CAMERA_REQUEST，宿主用 Camera2 拍 1280×720 JPEG 回送（需 `CAMERA`）。
- 任一路失败只影响该路，状态写日志，不拖垮 VM。

## 客机侧还差什么

客机需要读这些端口的实现，并且要挂到 Android 的 HAL 接口上：

1. `audio.primary.ortui.so`：实现 `audio_hw_device`，把 PCM 直接转发到 `ortui-hal-audio-out/in`。
2. Camera provider：实现 `android.hardware.camera.provider@2.4` 的 `ICameraProvider`，把 `CAMERA_REQUEST` 的 JPEG 包成 `CameraMetadata`。
3. Sensor HAL：把 20 ms 一帧的样本映射成 `sensors_poll_device_1` 事件。

这三件是 AOSP 侧模块，必须对着客机所用的 AOSP/GSI 源码树编，不能从 AndVM 的 so 里搬
（那套是 runsc/andbox 专用 ABI）。当前版本提供的是**稳定的宿主端与协议**，客机模块按此
协议实现即可，不用再改 QEMU。
