package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootProbeTest {

    @Test
    fun `no su and no uid0 means unrooted`() {
        val s = RootProbe.inspect(exists = { false }, exec = { null }, prop = { null })
        assertFalse(s.rooted)
        assertEquals("未 root", s.summary)
    }

    @Test
    fun `su binary present but not granted`() {
        val s = RootProbe.inspect(
            exists = { it == "/system/bin/su" },
            exec = { null },
            prop = { null }
        )
        assertTrue(s.rooted)
        assertFalse(s.granted)
        assertEquals("/system/bin/su", s.suPath)
    }

    @Test
    fun `uid 0 from su -c id means granted`() {
        val s = RootProbe.inspect(
            exists = { false },
            exec = { if (it.first() == "su") "uid=0(root) gid=0(root)" else null },
            prop = { null }
        )
        assertTrue(s.rooted)
        assertTrue(s.granted)
        assertEquals("已 root · su 授权生效", s.summary)
    }
}
