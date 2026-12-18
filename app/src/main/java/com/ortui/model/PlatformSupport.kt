// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.model

/**
 * Guest platform catalogue. The engine is deliberately separate from the UI:
 * a target can be listed and validated even when the current package does not
 * carry the matching firmware or device tree yet.
 *
 * Only two Apple boards are carried: iPhone 14 (iPhone14,7) and iPad Pro 2026
 * (iPad17,1). macOS is not a target any more — the kernel implements the iOS
 * user space, so a Mac restore image has nowhere to boot.
 */
enum class ApplePlatform(val label: String, val short: String) {
    IOS("iPhone · iOS", "iOS"),
    IPADOS("iPad · iPadOS", "iPadOS")
}

enum class SupportState(val label: String) {
    READY("可用"),
    EXPERIMENTAL("实验"),
    CATALOG("仅清单"),
    BLOCKED("不可用")
}

data class AppleTarget(
    val id: String,
    val platform: ApplePlatform,
    val title: String,
    val minVersion: Int,
    val engine: String,
    val state: SupportState,
    val detail: String,
    val firmware: String = ""
) {
    fun accepts(version: Int): Boolean = version >= minVersion
}

object PlatformSupport {

    val appleTargets: List<AppleTarget> = listOf(
        AppleTarget(
            id = "ios-26",
            platform = ApplePlatform.IOS,
            title = "iPhone 14",
            minVersion = 27,
            engine = "iDroid / 原生用户空间",
            state = SupportState.READY,
            detail = "iOS 27；设备树只有 iPhone14,7，机型表也只列这一台",
            firmware = "iPhone14,7 27.2.1 (24B156)"
        ),
        AppleTarget(
            id = "ipados-26",
            platform = ApplePlatform.IPADOS,
            title = "iPad Pro 2026",
            minVersion = 27,
            engine = "iDroid / 原生用户空间",
            state = SupportState.EXPERIMENTAL,
            detail = "iPadOS 27；设备树占位为 iPad17,1（M5），固件按机型从 Apple 拉取",
            firmware = "需 iPad17,1 设备树"
        )
    )

    fun apple(platform: ApplePlatform): AppleTarget =
        appleTargets.first { it.platform == platform }

    /** Explicit refusal text used by the iOS page instead of a silent black screen. */
    fun refusal(target: AppleTarget): String = when (target.state) {
        SupportState.READY -> ""
        SupportState.EXPERIMENTAL ->
            "${target.platform.label} ${target.minVersion} 已列入支持清单，但内核注册表只有 iPhone14,7 的设备树；" +
                "iPad Pro 2026（iPad17,1）启动前必须放入该板设备树，否则会被拒绝。"
        SupportState.CATALOG ->
            "${target.platform.label} ${target.minVersion}+ 当前仅做版本与镜像识别，本包未提供启动运行时。"
        SupportState.BLOCKED -> "${target.platform.label} 不可用。"
    }
}
