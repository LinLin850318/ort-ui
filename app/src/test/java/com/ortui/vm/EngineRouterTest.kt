package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EngineRouterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun elf(): File {
        val f = File(tmp.root, "g.elf")
        val b = ByteArray(64)
        b[0] = 0x7f; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = 2; b[5] = 1; b[18] = 183.toByte()
        f.writeBytes(b)
        return f
    }

    @Test
    fun `root always goes full`() {
        val c = EngineRouter.choose(RootState(rooted = true), elf(), venusReady = true)
        assertEquals(EngineKind.FULL, c.kind)
        assertTrue(c.ready)
    }

    @Test
    fun `no root with elf guest uses venus`() {
        val c = EngineRouter.choose(RootState(rooted = false), elf(), venusReady = true)
        assertEquals(EngineKind.VENUS, c.kind)
    }

    @Test
    fun `no root and no venus falls back to tcg`() {
        val c = EngineRouter.choose(RootState(rooted = false), elf(), venusReady = false)
        assertEquals(EngineKind.QEMU_TCG, c.kind)
    }

    @Test
    fun `bad guest reports the elf problem`() {
        val bad = File(tmp.root, "bad.img").apply { writeBytes(ByteArray(10)) }
        val c = EngineRouter.choose(RootState(rooted = false), bad, venusReady = true)
        assertEquals(EngineKind.QEMU_TCG, c.kind)
        assertFalse(c.ready)
    }
}
