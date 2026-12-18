package com.ortui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegeTest {

    @Test
    fun `shizuku wins over root`() {
        assertEquals(PrivilegeLevel.SHIZUKU, Privilege.choose(shizukuAlive = true, rootAlive = true))
    }

    @Test
    fun `root is used when shizuku is absent`() {
        assertEquals(PrivilegeLevel.ROOT, Privilege.choose(false, true))
    }

    @Test
    fun `no privilege means no command`() {
        assertEquals(PrivilegeLevel.NONE, Privilege.choose(false, false))
        assertNull(Privilege.wrap(PrivilegeLevel.NONE, "id"))
    }

    @Test
    fun `root wraps with su`() {
        assertEquals(listOf("su", "-c", "id"), Privilege.wrap(PrivilegeLevel.ROOT, "id"))
    }

    @Test
    fun `module loading needs real root`() {
        assertTrue(Privilege.canLoadModule(PrivilegeLevel.ROOT))
        assertFalse(Privilege.canLoadModule(PrivilegeLevel.SHIZUKU))
        assertTrue(Privilege.canMountBinderfs(PrivilegeLevel.SHIZUKU))
        assertFalse(Privilege.canMountBinderfs(PrivilegeLevel.NONE))
    }
}
