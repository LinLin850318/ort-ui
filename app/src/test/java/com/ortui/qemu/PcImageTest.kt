package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * ISO9660 探测与磁盘规划的纯 JVM 测试。镜像由测试自己按 ISO9660 结构写出，
 * 不依赖下载或外部工具。
 */
class PcImageTest {

    // ---------- ISO9660 fixture ----------

    private data class Entry(val name: String, val isDir: Boolean = false, val children: List<Entry> = emptyList())

    private fun buildIso(
        volumeLabel: String,
        root: List<Entry>,
        elTorito: Boolean = true
    ): File {
        val sectorSize = 2048
        val rootLba = 19
        val childLba = 20
        // Lay out child directories one after another.
        val childDirs = root.filter { it.isDir && it.children.isNotEmpty() }
        val childLbas = childDirs.mapIndexed { index, entry -> entry.name to childLba + index }.toMap()
        val lastSector = childLba + childDirs.size + 1
        val data = ByteArray(lastSector * sectorSize)

        fun put(offset: Int, bytes: ByteArray) = bytes.copyInto(data, offset)

        fun le32(value: Int): ByteArray = byteArrayOf(
            (value and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 24) and 0xFF).toByte()
        )

        fun le16(value: Int): ByteArray = byteArrayOf(
            (value and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte()
        )

        fun record(name: String, lba: Int, size: Int, isDir: Boolean): ByteArray {
            val nameBytes = name.toByteArray(StandardCharsets.ISO_8859_1)
            var length = 33 + nameBytes.size
            if (length % 2 == 1) length++
            val out = ByteArray(length)
            out[0] = length.toByte()
            le32(lba).copyInto(out, 2)
            le32(size).copyInto(out, 10)
            out[25] = if (isDir) 0x02 else 0x00
            out[28] = 1
            out[32] = nameBytes.size.toByte()
            nameBytes.copyInto(out, 33)
            return out
        }

        fun dirBytes(entries: List<Entry>, ownLba: Int): ByteArray {
            val records = entries.map { entry ->
                record(
                    name = entry.name + if (entry.isDir) "" else ";1",
                    lba = if (entry.isDir && entry.name in childLbas) childLbas.getValue(entry.name) else ownLba,
                    size = sectorSize,
                    isDir = entry.isDir
                )
            }
            return records.fold(ByteArray(0)) { acc, rec -> acc + rec }
        }

        // PVD
        val pvd = ByteArray(sectorSize)
        pvd[0] = 1
        "CD001".toByteArray().copyInto(pvd, 1)
        pvd[6] = 1
        volumeLabel.padEnd(32).toByteArray(StandardCharsets.ISO_8859_1).copyInto(pvd, 40)
        le32(lastSector).copyInto(pvd, 80)
        (le16(2048) + le16(2048)).copyInto(pvd, 128)
        record("\u0000", rootLba, sectorSize, true).copyInto(pvd, 156)
        put(16 * sectorSize, pvd)

        // El Torito boot record or the terminator at sector 17.
        val boot = ByteArray(sectorSize)
        if (elTorito) {
            boot[0] = 0
            "CD001".toByteArray().copyInto(boot, 1)
            boot[6] = 1
            val systemId = ByteArray(32)
            "EL TORITO SPECIFICATION".toByteArray().copyInto(systemId)
            systemId.copyInto(boot, 7)
            le32(18).copyInto(boot, 71)
            put(17 * sectorSize, boot)
            put(18 * sectorSize, ByteArray(sectorSize)) // boot catalog
            put(19 * sectorSize, ByteArray(sectorSize)) // terminator area (unused by parser)
        } else {
            boot[0] = 255.toByte()
            "CD001".toByteArray().copyInto(boot, 1)
            boot[6] = 1
            put(17 * sectorSize, boot)
        }

        put(rootLba * sectorSize, dirBytes(root, rootLba))
        childDirs.forEach { entry ->
            put(childLbas.getValue(entry.name) * sectorSize, dirBytes(entry.children, childLbas.getValue(entry.name)))
        }

        val file = Files.createTempFile("pc-iso", ".iso").toFile()
        file.writeBytes(data)
        return file
    }

    private fun testDir(): File = Files.createTempDirectory("pc-image").toFile()

    // ---------- ISO inspection ----------

    @Test
    fun `windows install iso is recognised from label and directory layout`() {
        val iso = buildIso(
            "WIN11",
            listOf(
                Entry("SETUP.EXE"),
                Entry("BOOTMGR"),
                Entry("SOURCES", isDir = true, children = listOf(Entry("INSTALL.WIM"), Entry("BOOT.WIM"))),
                Entry("EFI", isDir = true, children = listOf(Entry("BOOT")))
            )
        )
        try {
            assertTrue(IsoInspector.isIso(iso))
            val info = IsoInspector.inspect(iso)!!
            assertEquals(PcGuestKind.WINDOWS, info.guest)
            assertTrue(info.windowsSetup)
            assertTrue(info.bootable)
            assertEquals("WIN11", info.volumeLabel)
            assertTrue(info.summary().contains("Windows 安装盘"))
        } finally {
            iso.delete()
        }
    }

    @Test
    fun `windows label alone is not enough`() {
        val iso = buildIso("WIN98_DATA", listOf(Entry("README.TXT")))
        try {
            val info = IsoInspector.inspect(iso)!!
            assertEquals(PcGuestKind.OTHER, info.guest)
            assertFalse(info.windowsSetup)
        } finally {
            iso.delete()
        }
    }

    @Test
    fun `linux iso is recognised`() {
        val iso = buildIso(
            "ALPINE",
            listOf(
                Entry("BOOT", isDir = true, children = listOf(Entry("VMLINUZ-LTS"), Entry("INITRAMFS-LTS"))),
                Entry("ISOLINUX", isDir = true, children = listOf(Entry("ISOLINUX.BIN"))),
                Entry("APKINDX.TAR.GZ")
            )
        )
        try {
            val info = IsoInspector.inspect(iso)!!
            assertEquals(PcGuestKind.LINUX, info.guest)
            assertFalse(info.windowsSetup)
        } finally {
            iso.delete()
        }
    }

    @Test
    fun `freedos iso is recognised`() {
        val iso = buildIso("FREEDOS", listOf(Entry("KERNEL.SYS"), Entry("COMMAND.COM")))
        try {
            val info = IsoInspector.inspect(iso)!!
            assertEquals(PcGuestKind.FREEDOS, info.guest)
        } finally {
            iso.delete()
        }
    }

    @Test
    fun `non iso file returns null`() {
        val file = Files.createTempFile("not-iso", ".bin").toFile()
        file.writeBytes(ByteArray(64 * 1024) { 7 })
        try {
            assertFalse(IsoInspector.isIso(file))
            assertNull(IsoInspector.inspect(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `iso without el torito is not bootable`() {
        val iso = buildIso("DATA", listOf(Entry("README.TXT")), elTorito = false)
        try {
            val info = IsoInspector.inspect(iso)!!
            assertFalse(info.bootable)
            assertEquals(PcGuestKind.OTHER, info.guest)
        } finally {
            iso.delete()
        }
    }

    // ---------- disk planning ----------

    @Test
    fun `vhd and vhdx convert to qcow2`() {
        val vhd = PcDiskPlanner.plan("vpc", hasIso = false, windows = false)
        assertEquals(PcDiskAction.CONVERT_TO_QCOW2, vhd.action)
        assertEquals("vpc", vhd.sourceFormat)

        val vhdx = PcDiskPlanner.plan("vhdx", hasIso = true, windows = true)
        assertEquals(PcDiskAction.CONVERT_TO_QCOW2, vhdx.action)
        assertEquals("vhdx", vhdx.sourceFormat)
    }

    @Test
    fun `qcow2 and raw are used directly`() {
        assertEquals(PcDiskAction.USE_AS_IS, PcDiskPlanner.plan("qcow2", true, true).action)
        assertEquals("qcow2", PcDiskPlanner.plan("qcow2", true, true).diskFormat)
        assertEquals(PcDiskAction.USE_AS_IS, PcDiskPlanner.plan("raw", true, true).action)
        assertEquals("raw", PcDiskPlanner.plan("raw", true, true).diskFormat)
    }

    @Test
    fun `iso without disk creates a sparse install disk`() {
        val windows = PcDiskPlanner.plan(null, hasIso = true, windows = true)
        assertEquals(PcDiskAction.CREATE_FRESH, windows.action)
        assertEquals(32, windows.installSizeGb)
        assertEquals(16, PcDiskPlanner.plan(null, hasIso = true, windows = false).installSizeGb)
        assertEquals(PcDiskAction.NO_DISK, PcDiskPlanner.plan(null, hasIso = false, windows = false).action)
    }

    @Test
    fun `qemu-img command lines are exact`() {
        val plan = PcDiskPlanner.plan("vhd", hasIso = false, windows = false)
        val convert = plan.convertArgs(File("/tmp/disk.vhd"), File("/tmp/disk.qcow2"))
        assertEquals(
            listOf("convert", "-f", "vpc", "-O", "qcow2", "/tmp/disk.vhd", "/tmp/disk.qcow2"),
            convert
        )
        val create = PcDiskPlanner.plan(null, hasIso = true, windows = true)
            .createArgs(File("/tmp/system.qcow2"))
        assertEquals(
            listOf("create", "-f", "qcow2", "/tmp/system.qcow2", "32G"),
            create
        )
    }

    @Test
    fun `extensions are normalised and known`() {
        assertTrue(PcDiskPlanner.isDiskExtension("VHDX"))
        assertTrue(PcDiskPlanner.isDiskExtension("qcow2"))
        assertFalse(PcDiskPlanner.isDiskExtension("iso"))
        assertEquals("vpc", PcDiskPlanner.formatForExtension("VHD"))
        assertNull(PcDiskPlanner.formatForExtension("txt"))
    }

    // ---------- content sniffing ----------

    @Test
    fun `sniffs qcow2 vhdx vhd vmdk vdi and iso`() {
        val dir = testDir()
        try {
            val qcow2 = File(dir, "a.qcow2").apply { writeBytes("QFI\u00fb".toByteArray(StandardCharsets.ISO_8859_1) + ByteArray(32)) }
            assertEquals("qcow2", PcDiskFormat.sniff(qcow2))

            val vhdx = File(dir, "a.vhdx").apply { writeBytes("vhdxfile".toByteArray() + ByteArray(32)) }
            assertEquals("vhdx", PcDiskFormat.sniff(vhdx))

            val vmdk = File(dir, "a.vmdk").apply { writeBytes("KDMV".toByteArray() + ByteArray(32)) }
            assertEquals("vmdk", PcDiskFormat.sniff(vmdk))

            val vdi = File(dir, "a.vdi").apply { writeBytes(byteArrayOf(0x7F, 0x10, 0xDA.toByte(), 0xBE.toByte()) + ByteArray(32)) }
            assertEquals("vdi", PcDiskFormat.sniff(vdi))

            val vhd = File(dir, "a.vhd").apply {
                writeBytes(ByteArray(1024))
                val raf = java.io.RandomAccessFile(this, "rw")
                raf.seek(512)
                raf.write("conectix".toByteArray())
                raf.close()
            }
            assertEquals("vpc", PcDiskFormat.sniff(vhd))

            val iso = File(dir, "a.iso").apply {
                val bytes = ByteArray(0x8006)
                "CD001".toByteArray().copyInto(bytes, 0x8001)
                writeBytes(bytes)
            }
            assertEquals("iso", PcDiskFormat.sniff(iso))

            assertNull(PcDiskFormat.sniff(File(dir, "empty.bin").apply { writeBytes(ByteArray(4)) }))
        } finally {
            dir.deleteRecursively()
        }
    }
}
