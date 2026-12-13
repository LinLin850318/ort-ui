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
