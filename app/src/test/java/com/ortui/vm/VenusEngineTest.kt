package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VenusEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun elf(machine: Int = 183, klass: Int = 2, size: Int = 128): File {
        val f = File(tmp.root, "guest-${machine}-${klass}-${size}.elf")
        val b = ByteArray(size)
        b[0] = 0x7f; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = klass.toByte(); b[5] = 1
        b[18] = (machine and 0xff).toByte()
        b[19] = ((machine shr 8) and 0xff).toByte()
        f.writeBytes(b)
        return f
    }

    @Test
    fun `aarch64 elf passes`() {
        assertNull(VenusEngine.elfProblem(elf()))
        assertTrue(VenusEngine.isRunnableGuest(elf()))
    }

    @Test
    fun `x86 elf is rejected by machine`() {
        val p = VenusEngine.elfProblem(elf(machine = 62))
        assertTrue(p!!.contains("aarch64"))
    }

    @Test
    fun `truncated download is caught`() {
        val p = VenusEngine.elfProblem(elf(size = 32))
        assertTrue(p!!.contains("下载"))
    }

    @Test
    fun `missing file is caught`() {
        assertEquals("文件不存在", VenusEngine.elfProblem(File(tmp.root, "nope.elf")))
    }

    private fun kernelFile(withMagic: Boolean = true, size: Int = 0x200): File {
        val f = File(tmp.root, "Image-$withMagic-$size")
        val b = ByteArray(size)
        if (withMagic) {
            b[0x38] = 'A'.code.toByte(); b[0x39] = 'R'.code.toByte()
            b[0x3a] = 'M'.code.toByte(); b[0x3b] = 0x64
        }
        f.writeBytes(b)
        return f
    }

    @Test
    fun `arm64 kernel image is recognised`() {
        assertNull(VenusEngine.imageProblem(kernelFile()))
        assertTrue(VenusEngine.isKernelImage(kernelFile()))
    }

    @Test
    fun `boot img without ARM magic is rejected`() {
        val p = VenusEngine.imageProblem(kernelFile(withMagic = false))
        assertTrue(p!!.contains("boot.img"))
    }

    @Test
    fun `kernel command carries mem dtb disk`() {
        val bin = File(tmp.root, "libvenus.so")
        val img = kernelFile()
        val dtb = File(tmp.root, "vm.dtb").apply { writeBytes(ByteArray(8)) }
        val disk = File(tmp.root, "data.img").apply { writeBytes(ByteArray(8)) }
        val cmd = VenusEngine.kernelCommand(bin, img, dtb, disk, memMb = 2048)
        assertEquals("--kernel", cmd[1])
        assertEquals(img.absolutePath, cmd[2])
        assertTrue(cmd.contains("--dtb"))
        assertTrue(cmd.contains("--disk"))
        assertEquals("2048", cmd[cmd.indexOf("--mem") + 1])
    }

    @Test
    fun `vnc and gpu flags are appended in order`() {
        val bin = File(tmp.root, "libvenus.so")
        val guest = elf()
        val cmd = VenusEngine.command(bin, guest, vncPort = 5901, gpu = 640 to 360)
        assertEquals("--vnc", cmd[2])
        assertEquals("5901", cmd[3])
        assertEquals("--gpu", cmd[4])
        assertEquals("640x360", cmd[5])
    }

    @Test
    fun `kernel command carries aurora flags`() {
        val bin = File(tmp.root, "libvenus.so")
        val cmd = VenusEngine.kernelCommand(
            bin, kernelFile(), vncPort = 5902, gpu = 1280 to 720
        )
        assertTrue(cmd.contains("--vnc"))
        assertEquals("1280x720", cmd[cmd.indexOf("--gpu") + 1])
    }

    @Test
    fun `command puts guest after binary`() {
        val bin = File(tmp.root, "libvenus.so")
        val guest = elf()
        val cmd = VenusEngine.command(bin, guest)
        assertEquals(bin.absolutePath, cmd[0])
        assertEquals(guest.absolutePath, cmd[1])
        assertFalse(cmd.contains("--trace"))
    }
}
