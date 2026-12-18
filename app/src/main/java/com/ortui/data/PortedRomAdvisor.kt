// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.util.Locale

/**
 * 跨机移植包（酷安 / 社区里"其他机型的系统修改版"）的启动可行性体检。
 *
 * 这类包的特点：system 来自另一台手机，带着那台机器的 vendor HAL、GPU 驱动、内核 dtb。
 * 判断只看两处证据 —— system 与 vendor 里真实的 build.prop（从镜像里读，不信包名），
 * 以及包里实际有哪些分区文件。结论只有三档：能跑、要换件、跑不了，每条都写依据。
 */
object PortedRomAdvisor {

    enum class Level { BLOCKER, WARN, OK }

    data class Finding(val level: Level, val title: String, val detail: String)

    data class Report(
        val romBrand: String,
        val romDevice: String,
        val romSdk: Int,
        val romPlatform: String,
        val romFingerprint: String,
        val vendorFingerprint: String,
        val partitions: List<String>,
        val findings: List<Finding>
    ) {
        val blockers: List<Finding> get() = findings.filter { it.level == Level.BLOCKER }
        val warnings: List<Finding> get() = findings.filter { it.level == Level.WARN }

        /** 一句话结论：给启动页标题下面那行用。 */
        fun verdict(): String = when {
            findings.isEmpty() -> "没有读到可判断的信息"
            blockers.isNotEmpty() -> "跨机包，${blockers.size} 处必须先换件"
            warnings.isNotEmpty() -> "可以试跑，${warnings.size} 处需要按提示换件"
            else -> "与 virt 平台兼容，可直接试跑"
        }
    }

    private val REAL_SOC = listOf(
        "qcom", "msm", "sm8", "sm7", "mt", "mtk", "exynos", "universal", "kirin", "hi3",
        "tensor", "gs101", "oriole", "raviole", "sparta", "sun", "pineapple", "crow"
    )

    /** 从拆好的目录里读真实属性再分析；读不到 image 时只会给一条"读不到"的提示。 */
    fun scan(files: List<File>): Report {
        val system = files.firstOrNull { it.name.lowercase(Locale.US).startsWith("system") && it.length() > 0 }
        val vendor = files.firstOrNull { it.name.lowercase(Locale.US).startsWith("vendor") && it.length() > 0 }
        val systemProps = system?.let { runCatching { ImageContents.androidProps(it) }.getOrDefault(emptyMap()) }
            ?: emptyMap()
        val vendorProps = vendor?.let { runCatching { ImageContents.androidProps(it) }.getOrDefault(emptyMap()) }
            ?: emptyMap()
        return analyze(systemProps, vendorProps, files.map { it.name })
    }

    /** 纯函数，测试直接喂属性表。 */
    fun analyze(
        systemProps: Map<String, String>,
        vendorProps: Map<String, String>,
        fileNames: List<String>
    ): Report {
        val findings = mutableListOf<Finding>()
        val lower = fileNames.map { it.lowercase(Locale.US) }
        val partitions = lower.mapNotNull { name ->
            val base = name.substringBefore('.').removeSuffix("_a").removeSuffix("_b")
            base.takeIf { it in setOf("system", "system_ext", "vendor", "product", "odm", "boot", "dtbo", "super", "vbmeta") }
        }.distinct()

        fun prop(vararg keys: String): String =
            keys.firstNotNullOfOrNull { key ->
                systemProps[key]?.takeIf { it.isNotBlank() } ?: vendorProps[key]?.takeIf { it.isNotBlank() }
            }.orEmpty()

        val platform = prop("ro.board.platform", "ro.hardware", "ro.product.board").lowercase(Locale.US)
        val device = prop("ro.product.device", "ro.product.vendor.device")
        val brand = prop("ro.product.brand", "ro.product.vendor.brand")
        val sdk = prop("ro.build.version.sdk").toIntOrNull() ?: 0
        val fingerprint = prop("ro.system.build.fingerprint", "ro.build.fingerprint")
        val vendorFingerprint = prop("ro.vendor.build.fingerprint", "ro.build.fingerprint")

        if (systemProps.isEmpty()) {
            findings += Finding(
                Level.WARN,
                "读不到 system 属性",
                "system 里没有可读的 build.prop（可能是 sparse 未转换、或分区名不规范），下面只能按文件名判断。"
            )
        }

        val realSoc = REAL_SOC.firstOrNull { platform.contains(it) }
        if (realSoc != null) {
            findings += Finding(
                Level.BLOCKER,
                "vendor 是真机 SoC 的（$platform）",
                "包里的 vendor 带 $realSoc 的 HAL 与 GPU 驱动，virt 板子上没有对应总线；只能取 system/system_ext/product，" +
                    "vendor 换成通用 GSI 的，否则 init 会在 hwservicemanager 阶段卡住。"
            )
        } else if (platform.isNotBlank() && (platform.contains("ranchu") || platform.contains("goldfish") ||
                platform.contains("virt") || platform.contains("emulator"))
        ) {
            findings += Finding(Level.OK, "平台是虚拟设备（$platform）", "vendor 面向 virt/goldfish，这是 GSI 或模拟器系包，直接可用。")
        }

        val abi = prop("ro.product.cpu.abilist", "ro.product.cpu.abi")
        if (abi.isNotBlank() && !abi.contains("arm64") && !abi.contains("x86_64")) {
            findings += Finding(
                Level.BLOCKER,
                "只提供 32 位 ABI（$abi）",
                "本引擎的 virt 客机按 64 位内核配置，32 位 system 起不来；需要 32 位内核和 32 位 virt 板级配置，本版本不提供。"
            )
        }

        if (partitions.contains("boot")) {
            findings += Finding(
                Level.WARN,
                "boot.img 是原机内核",
                "内核里带的是原机 dts/dtb，和 virt 的 GICv3/PL011/virtio-mmio 对不上；启动会走本应用补的通用内核，" +
                    "原 boot.img 只在能找到匹配内核时才会被采用。"
            )
        } else if (partitions.contains("system")) {
            findings += Finding(
                Level.WARN,
                "包里没有 boot.img",
                "需要配一个和 system 的 SDK 匹配的通用内核（本页的「自动补文件」会先找本机可用的）。"
            )
        }

        if (sdk >= 31 && partitions.contains("boot")) {
            findings += Finding(
                Level.WARN,
                "Android $sdk 需要 5.4 以上内核",
                "SDK $sdk 的 system 依赖 eBPF 与新的 binder 特性；配 4.x 内核会在 system_server 起来前失败。"
            )
        }

        if (partitions.contains("super")) {
            findings += Finding(
                Level.OK,
                "动态分区（super.img）",
                "导入时会解析 LP metadata 拆成 system/vendor/product 等逻辑分区；super 的声明尺寸必须能放进设备的可用空间。"
            )
        }

        if (partitions.contains("vbmeta")) {
            findings += Finding(Level.OK, "带 vbmeta", "本引擎不走 verified boot，vbmeta 不参与校验，不需要手动 disable-verity。")
        }

        if (systemProps["ro.debuggable"] == "0" && systemProps["ro.build.type"] == "user") {
            findings += Finding(Level.WARN, "user 版（不可调试）", "adb 可能被 ro.adb.secure 关掉；要调试得先用本页的 Root 提取 boot 再改。")
        }

        if (brand.isNotBlank() && vendorProps["ro.product.vendor.brand"].orEmpty().isNotBlank() &&
            !vendorProps["ro.product.vendor.brand"].orEmpty().equals(brand, true)
        ) {
            findings += Finding(
                Level.WARN,
                "system 与 vendor 不同品牌",
                "system 是 $brand，vendor 是 ${vendorProps["ro.product.vendor.brand"]}：典型的跨机移植，Compatibility Matrix 可能不匹配。"
            )
        }

        if (fingerprint.isNotBlank() && vendorFingerprint.isNotBlank() && fingerprint != vendorFingerprint) {
            findings += Finding(
                Level.OK,
                "system/vendor 指纹不同",
                "跨机包的常见形态；只要 vendor 面向 virt，指纹不同不影响启动。"
            )
        }

        return Report(
            romBrand = brand,
            romDevice = device,
            romSdk = sdk,
            romPlatform = platform,
            romFingerprint = fingerprint,
            vendorFingerprint = vendorFingerprint,
            partitions = partitions,
            findings = findings
        )
    }
}