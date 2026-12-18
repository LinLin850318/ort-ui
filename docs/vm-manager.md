# 虚拟机管理内核（等价 AndVM 的实例操作）

`data/VmManager.kt` 负责实例目录的全部读写，`qemu/VmTuning.kt` 负责把可调项翻成 QEMU 参数。
两者都不依赖 UI，单元测试直接覆盖。

## 目录与备份包

```
<files>/vms/<id>/manifest.txt     键值清单（format=ortui-vm/1）
<files>/vms/<id>/images/          system/vendor/product/boot…
<files>/vms/<id>/userdata.img     用户数据
<files>/vms/<id>/slim.txt         已精简组件
<files>/vms/<id>/snapshots/       快照状态
<files>/vms/<id>/content/         导入导出的文件（Download 子目录）
```

备份就是普通 zip（`manifest.txt` + `images/` + 可选 `userdata.img` + `slim.txt`），
所以既能用「导入 ROM」恢复，也能直接拷到别的设备。导入会拒绝 `../` 与绝对路径。

## 操作对照

| AndVM 操作 | 这里的实现 |
| --- | --- |
| 删除虚拟机 | `delete(id)`，整目录 |
| 重置虚拟机数据 | `resetData(id)`，只删 userdata 与快照 |
| 导出虚拟机 | `export(id, zip, includeUserData)` |
| 导入备份 | `importBackup(zip)`，新 id，不覆盖 |
| 复制虚拟机 | `clone(id)`，复制镜像 + slim.txt，不复制 userdata |
| 保留数据重装 | `reinstall(id, newImages)`，换 images，留 userdata/slim |
| 刷机 / 补丁 | 复用 `reinstall`（补丁包按同样方式给 images） |
| 精简组件 | `slim(id, list)` / `restoreComponents(id, list)`，清单落 `slim.txt` |
| 导出内容 | `exportContent(id, relPath, destDir)` |
| 导入内容 | `importContent(id, files)` → `content/Download` |
| 概览 | `overview(id)`、`fingerprint(id)` |

## 配置项落点

| 配置 | 落点 |
| --- | --- |
| 端口映射 | slirp `hostfwd=tcp:127.0.0.1:<host>-:<guest>` |
| 共享文件夹 | `-virtfs local,path=…,mount_tag=ortui_share,security_model=none` |
| SELinux | `-append androidboot.selinux=permissive/enforcing` |
| 分辨率 | `virtio-gpu-pci,xres=…,yres=…` |
| 网络开关 | `androidboot.ortui.network=off` |
| DPI / build.prop / GLES / 剪贴板 / 通知 / 代理 | 写进 `buildPropOverrides()`，由客机侧读取执行 |

快照仍走既有 QMP（`savevm` / `loadvm`）；宿主内核引擎（容器运行时）目前只记录选择，
没有对应实现，不假装可用。

## 还没做的

- 管理界面：现在只有内核与命令行接线，没接 Compose 页面。
- 客机侧：`audio.primary.ortui`、camera provider、sensor HAL、以及读取 `ortui.*` 属性的 init 脚本。
