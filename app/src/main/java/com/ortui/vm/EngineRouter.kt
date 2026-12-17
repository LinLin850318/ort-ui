// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import java.io.File

/** 三条引擎，按设备能力与客机形态选，不是全都往 QEMU 里塞。 */
enum class EngineKind { FULL, QEMU_TCG, VENUS, VENUS_KERNEL }

data class EngineChoice(
    val kind: EngineKind,
    val reason: String,
    val blockers: List<String> = emptyList()
) {
    val ready: Boolean get() = blockers.isEmpty()
}

/**
 * 引擎路由：
 * - 有 root：整机引擎（KVM + virtio + UEFI/GSI，画面走 VNC），SurfaceFlinger 才能跑得动。
 * - 无 root 且客机是 aarch64 静态 ELF：Venus 用户态解释器，直接跑，不需要任何特权。
 * - 其他（无 root 但要跑 Android/PC 镜像）：QEMU TCG，慢但能起。
 */
object EngineRouter {

    fun choose(root: RootState, guest: File?, venusReady: Boolean): EngineChoice {
        if (root.rooted) {
            return EngineChoice(EngineKind.FULL, "已 root：整机引擎（KVM + virtio + VNC）")
        }
        if (guest != null && venusReady && VenusEngine.isKernelImage(guest)) {
            return EngineChoice(
                EngineKind.VENUS_KERNEL,
                "未 root：Venus 直接引导 arm64 Image（自建 DTB + virtio-mmio，纯软件模拟）"
            )
        }
        if (guest != null && venusReady && VenusEngine.isRunnableGuest(guest)) {
            return EngineChoice(EngineKind.VENUS, "未 root：Venus 用户态引擎直接解释执行")
        }
        return EngineChoice(
            EngineKind.QEMU_TCG,
            "未 root：回退 QEMU TCG（无硬件加速，SurfaceFlinger 会慢）",
            blockers = if (guest != null && !VenusEngine.isRunnableGuest(guest))
                listOfNotNull(VenusEngine.elfProblem(guest), VenusEngine.imageProblem(guest))
            else emptyList()
        )
    }
}
