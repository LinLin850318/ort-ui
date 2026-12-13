package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitModuleTest {

    @Test
    fun `android 14 maps to kernel 6_1`() {
        assertEquals("6.1", SplitModule.gkiFor(14)?.kernel)
        assertTrue(SplitModule.kernelMatches(14, "6.1.75-android14"))
    }

    @Test
    fun `android 14 refuses a 4_19 kernel`() {
        assertFalse(SplitModule.kernelMatches(14, "4.19.325"))
    }

    @Test
    fun `18 is marked beta and 10 is phase 2`() {
        assertTrue(SplitModule.gkiFor(18)!!.beta)
        assertTrue(SplitModule.gkiFor(10)!!.phase2)
        assertFalse(SplitModule.kernelMatches(99, "6.1"))
    }

    @Test
    fun `insmod needs real root`() {
        assertNull(SplitModule.loadCommands(PrivilegeLevel.SHIZUKU, "/data/local/tmp/ortui_split.ko"))
        val cmds = SplitModule.loadCommands(PrivilegeLevel.ROOT, "/data/local/tmp/ortui_split.ko")
        assertEquals(3, cmds!!.size)
        assertTrue(cmds.last().joinToString(" ").contains("insmod"))
        assertTrue(cmds.last().joinToString(" ").contains("helper="))
    }

    @Test
    fun `limits are bytes and microseconds`() {
        val l = SplitModule.limits(7, 4096, 4, 512)
        assertEquals(4096L * 1024 * 1024, l[0])
        assertEquals(400_000L, l[1])
        assertEquals(100_000L, l[2])
        assertEquals(512L, l[3])
        assertEquals(7L, l[4])
    }
}
