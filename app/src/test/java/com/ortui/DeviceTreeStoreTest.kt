package com.ortui

import com.ortui.data.DeviceTreeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设备树文件名：Apple 对 A 系列用板号，对 M 系列用 SoC 名，两种都要认得。 */
class DeviceTreeStoreTest {

    @Test
    fun canonicalNameIsLowercaseBoard() {
        assertEquals("DeviceTree.j817ap.im4p", DeviceTreeStore.fileName("J817AP"))
        assertEquals("DeviceTree.apple.m5.im4p", DeviceTreeStore.fileName("apple.m5"))
    }

    @Test
    fun boardOfHandlesBothNamingStyles() {
        assertEquals("j817ap", DeviceTreeStore.boardOf("DeviceTree.j817ap.im4p"))
        assertEquals("apple.m5", DeviceTreeStore.boardOf("DeviceTree.apple.m5.im4p"))
        assertNull(DeviceTreeStore.boardOf("System.dmg.aea"))
        assertNull(DeviceTreeStore.boardOf("DeviceTree.j817ap"))
    }

    @Test
    fun boardOfToleratesCase() {
        assertEquals("j820ap", DeviceTreeStore.boardOf("devicetree.J820AP.IM4P"))
    }

    @Test
    fun isTreeAcceptsSoCNames() {
        assertTrue(DeviceTreeStore.isTree("DeviceTree.apple.m5.im4p"))
        assertTrue(DeviceTreeStore.isTree("firmware/DeviceTree.j820ap.im4p"))
        assertFalse(DeviceTreeStore.isTree("System.dmg.aea"))
    }

    @Test
    fun pickTreePrefersBoardMatch() {
        val names = listOf("System.dmg.aea", "DeviceTree.apple.m5.im4p", "DeviceTree.j820ap.im4p")
        assertEquals("DeviceTree.j820ap.im4p", DeviceTreeStore.pickTree(names, "j820ap"))
    }

    @Test
    fun pickTreeFallsBackToSoCName() {
        val names = listOf("System.dmg.aea", "cryptex1.dmg.aea", "DeviceTree.apple.m5.im4p")
        assertEquals("DeviceTree.apple.m5.im4p", DeviceTreeStore.pickTree(names, "j820ap"))
    }

    @Test
    fun pickTreeReturnsNullWhenAbsent() {
        assertNull(DeviceTreeStore.pickTree(listOf("System.dmg.aea"), "j820ap"))
    }
}
