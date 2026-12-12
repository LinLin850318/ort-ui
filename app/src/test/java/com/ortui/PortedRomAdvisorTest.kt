package com.ortui

import com.ortui.data.PortedRomAdvisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 跨机移植包体检：只看真实属性与分区清单，不猜。 */
class PortedRomAdvisorTest {

    private fun props(vararg pairs: Pair<String, String>) = mapOf(*pairs)

    private fun baseSystemProps() = props(
        "ro.product.brand" to "Redmi",
        "ro.product.device" to "marble",
        "ro.build.version.sdk" to "33",
        "ro.product.cpu.abilist" to "arm64-v8a,armeabi-v7a,armeabi",
        "ro.build.type" to "user",
        "ro.debuggable" to "0"
    )

    @Test
    fun realSocVendorIsBlocker() {
        val report = PortedRomAdvisor.analyze(
            baseSystemProps() + ("ro.build.fingerprint" to "Redmi/marble/marble:13/TKQ1/x:user/release-keys"),
            props("ro.board.platform" to "sm8450", "ro.product.vendor.brand" to "Redmi"),
            listOf("system.img", "vendor.img", "boot.img", "vbmeta.img")
        )
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.BLOCKER && it.title.contains("真机 SoC") })
        assertTrue(report.verdict().contains("必须先换件"))
    }

    @Test
    fun goldfishVendorPassesPlatformCheck() {
        val report = PortedRomAdvisor.analyze(
            baseSystemProps(),
            props("ro.hardware" to "ranchu", "ro.board.platform" to "goldfish"),
            listOf("system.img", "vendor.img")
        )
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.OK && it.title.contains("虚拟设备") })
        assertTrue(report.findings.none { it.level == PortedRomAdvisor.Level.BLOCKER })
    }

    @Test
    fun only32BitAbiIsBlocker() {
        val report = PortedRomAdvisor.analyze(
            baseSystemProps() + ("ro.product.cpu.abilist" to "armeabi-v7a,armeabi"),
            emptyMap(),
            listOf("system.img", "vendor.img")
        )
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.BLOCKER && it.title.contains("32 位") })
    }

    @Test
    fun missingBootWarnsAboutKernel() {
        val report = PortedRomAdvisor.analyze(baseSystemProps(), emptyMap(), listOf("system.img", "vendor.img"))
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.WARN && it.title.contains("没有 boot.img") })
    }

    @Test
    fun bootImgWarnsAboutOriginalDeviceTree() {
        val report = PortedRomAdvisor.analyze(baseSystemProps(), emptyMap(), listOf("system.img", "boot.img"))
        assertTrue(report.findings.any { it.title.contains("原机内核") })
    }

    @Test
    fun highSdkWarnsAboutKernelVersion() {
        val report = PortedRomAdvisor.analyze(baseSystemProps(), emptyMap(), listOf("system.img", "boot.img"))
        assertTrue(report.findings.any { it.title.contains("5.4") })
    }

    @Test
    fun superAndVbmetaAreReportedAsOk() {
        val report = PortedRomAdvisor.analyze(
            baseSystemProps(),
            props("ro.board.platform" to "virtio"),
            listOf("super.img", "vbmeta.img", "system.img", "vendor.img")
        )
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.OK && it.title.contains("动态分区") })
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.OK && it.title.contains("vbmeta") })
    }

    @Test
    fun noPropsStillProducesWarning() {
        val report = PortedRomAdvisor.analyze(emptyMap(), emptyMap(), emptyList())
        assertTrue(report.findings.any { it.level == PortedRomAdvisor.Level.WARN && it.title.contains("读不到 system 属性") })
    }

    @Test
    fun userBuildIsFlagged() {
        val report = PortedRomAdvisor.analyze(baseSystemProps(), emptyMap(), listOf("system.img", "boot.img"))
        assertTrue(report.findings.any { it.title.contains("user 版") })
    }

    @Test
    fun partitionNamesAreNormalized() {
        val report = PortedRomAdvisor.analyze(
            baseSystemProps(),
            emptyMap(),
            listOf("system_a.img", "vendor_a.img", "boot_a.img", "unrelated.txt")
        )
        assertTrue(report.partitions.containsAll(listOf("system", "vendor", "boot")))
        assertTrue(report.partitions.none { it.contains("_a") })
    }

    @Test
    fun vendorBrandMismatchIsReported() {
        val report = PortedRomAdvisor.analyze(
            baseSystemProps(),
            props("ro.product.vendor.brand" to "OnePlus"),
            listOf("system.img", "vendor.img")
        )
        assertTrue(report.findings.any { it.title.contains("不同品牌") })
    }

    @Test
    fun brandAndDeviceAreSurfaced() {
        val report = PortedRomAdvisor.analyze(baseSystemProps(), emptyMap(), listOf("system.img"))
        assertEquals("Redmi", report.romBrand)
        assertEquals("marble", report.romDevice)
        assertEquals(33, report.romSdk)
    }
}