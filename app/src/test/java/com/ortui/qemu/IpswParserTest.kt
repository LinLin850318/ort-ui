package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A synthetic IPSW archive proves the offline parser end to end. */
class IpswParserTest {

    private val manifest = """
        <?xml version="1.0" encoding="UTF-8"?>
        <plist version="1.0">
        <dict>
          <key>ProductVersion</key><string>17.5.1</string>
          <key>ProductBuildVersion</key><string>21F90</string>
          <key>SupportedProductTypes</key>
          <array><string>iPhone15,2</string><string>iPhone15,3</string></array>
        </dict>
        </plist>
    """.trimIndent()

    @Test
    fun classifiesIpadAndMacFirmware() {
        fun make(types: String, name: String): File {
            val file = File.createTempFile("platform", ".ipsw")
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("BuildManifest.plist"))
                zip.write("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <plist version="1.0"><dict>
                    <key>ProductVersion</key><string>26.0</string>
                    <key>SupportedProductTypes</key><array>$types</array>
                    </dict></plist>
                """.trimIndent().toByteArray())
                zip.closeEntry()
            }
            return file
        }
        val ipad = make("<string>iPad14,3</string>", "ipad")
        val mac = make("<string>Mac14,2</string>", "mac")
        try {
            assertEquals(com.ortui.model.ApplePlatform.IPADOS, IpswParser.parse(ipad).platform)
            // macOS is no longer a platform: a UniversalMac archive is recognised and
            // reported, never classified as something the package could boot.
            assertEquals(com.ortui.model.ApplePlatform.IOS, IpswParser.parse(mac).platform)
            assertTrue(IpswParser.parse(mac).notes.any { it.contains("macOS") })
        } finally {
            ipad.delete()
            mac.delete()
        }
    }

    @Test
    fun parsesSyntheticIpsw() {
        val file = File.createTempFile("synthetic", ".ipsw")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("BuildManifest.plist"))
                zip.write(manifest.toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("kernelcache.release.iphone15"))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("Firmware/dfu/iBSS.iphone15.RELEASE.im4p"))
                zip.write(byteArrayOf(4, 5, 6))
                zip.closeEntry()
            }
            val info = IpswParser.parse(file)
            assertEquals("17.5.1", info.productVersion)
            assertEquals("21F90", info.buildVersion)
            assertTrue(info.supportedDevices.contains("iPhone15,2"))
            assertTrue(info.kernelCache.any { it.contains("kernelcache.release") })
            assertTrue(info.components.contains("BuildManifest.plist"))
            assertTrue(info.signatureStatus.contains("TSS"))
            assertTrue(info.notes.any { it.contains("iBoot") || it.contains("签名") })
        } finally {
            file.delete()
        }
    }
}
