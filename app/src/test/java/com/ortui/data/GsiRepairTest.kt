package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPInputStream

class GsiRepairTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun ramdiskIsARealGzippedNewcArchive() {
        val bytes = GsiRepair.ramdisk()
        val raw = GZIPInputStream(bytes.inputStream()).readBytes()
        assertEquals("070701", String(raw, 0, 6, Charsets.US_ASCII))
        val text = String(raw, Charsets.ISO_8859_1)
        assertTrue(text.contains("init"))
        assertTrue(text.contains("TRAILER!!!"))
        // every header starts on a 4-byte boundary
        assertEquals(0, (raw.size) % 4)
    }

    @Test fun presetsAreWrittenOnceAndDescribeThemselves() {
        val dir = tmp.newFolder("image")
        File(dir, "system.img").writeBytes(ByteArray(4096))
        val image = com.ortui.model.SystemImage(
            id = "x", name = "gsi", kind = com.ortui.model.ImageKind.ANDROID_GSI,
            arch = "arm64-v8a", format = "img", sizeBytes = 4096, sha256 = "",
            importedAt = 0, dir = dir.path, bootDisk = "", files = listOf("system.img"),
            bootable = false, note = ""
        )
        val added = GsiRepair.writePresets(image)
        assertTrue(added.any { it.endsWith("fstab.ranchu") })
        assertTrue(added.any { it.endsWith("ramdisk.cpio.gz") })
        assertEquals(0, GsiRepair.writePresets(image).size)
        assertTrue(GsiRepair.missingParts(image).any { it.startsWith("boot.img") })
        assertTrue(GsiRepair.missingParts(image).any { it.startsWith("vendor.img") })
    }
}
