package com.ortui.model

/**
 * Guest platform catalogue. The engine is deliberately separate from the UI:
 * a target can be listed and validated even when the current package does not
 * carry the matching firmware or device tree yet.
 */
enum class ApplePlatform(val label: String, val short: String) {
    IOS("iPhone · iOS", "iOS"),
    IPADOS("iPad · iPadOS", "iPadOS"),
    MACOS("Mac · macOS", "macOS")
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
            title = "iPhone",
            minVersion = 26,
            engine = "iDroid / 原生用户空间",
            state = SupportState.READY,
            detail = "iOS 26 及以上；当前内置固件 iPhone14,7 · 27.2.1",
            firmware = "iPhone14,7 27.2.1 (24B156)"
        ),
        AppleTarget(
            id = "ipados-26",
            platform = ApplePlatform.IPADOS,
            title = "iPad",
            minVersion = 26,
            engine = "iDroid / 原生用户空间",
            state = SupportState.EXPERIMENTAL,
            detail = "iPadOS 26 及以上；需要 iPad 设备树与匹配的 iPadOS 固件",
            firmware = "需 iPad 设备树"
        ),
        AppleTarget(
            id = "macos-26",
            platform = ApplePlatform.MACOS,
            title = "Mac",
            minVersion = 26,
            engine = "iDroid / Apple Silicon 用户空间",
            state = SupportState.CATALOG,
            detail = "macOS 26 及以上；需要 Apple Silicon 恢复镜像与 Mac 设备描述",
            firmware = "需 macOS 恢复镜像"
        )
    )

    fun apple(platform: ApplePlatform): AppleTarget =
        appleTargets.first { it.platform == platform }

    /** Explicit refusal text used by the iOS page instead of a silent black screen. */
    fun refusal(target: AppleTarget): String = when (target.state) {
        SupportState.READY -> ""
        SupportState.EXPERIMENTAL ->
            "${target.platform.label} ${target.minVersion}+ 已列入支持清单，但当前 APK 只内置 iPhone14,7 的设备树与固件；" +
                "启动 ${target.platform.short} 前必须放入对应 iPad 设备树，否则会被拒绝。"
        SupportState.CATALOG ->
            "${target.platform.label} ${target.minVersion}+ 当前仅做版本与镜像识别；" +
                "macOS 需要 Apple Silicon 恢复镜像和 Mac 设备描述，本包未提供启动运行时。"
        SupportState.BLOCKED -> "${target.platform.label} 不可用。"
    }
}
