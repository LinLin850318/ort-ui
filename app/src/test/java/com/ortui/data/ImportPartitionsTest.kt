package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPartitionsTest {

    @Test
    fun keyDropsDirectoryExtensionAndSlot() {
        assertEquals("system", ImportPartitions.key("images/system.img"))
        assertEquals("system", ImportPartitions.key("system_a.img"))
        assertEquals("system", ImportPartitions.key("SYSTEM_B.IMG"))
        assertEquals("vendor", ImportPartitions.key("vendor_ab.img"))
    }

    @Test
    fun nonImageEntriesAreIgnored() {
        val choices = ImportPartitions.fromEntries(
            listOf(
                "system.img" to 1024L,
                "payload.bin" to 2048L,
                "system.transfer.list" to 16L,
                "system.new.dat.br" to 32L,
                "META-INF/com/google/android/update-binary" to 8L
            )
        )
        assertEquals(listOf("system"), choices.map { it.key })
    }

    @Test
    fun slotPairsCollapseIntoOneRow() {
        val choices = ImportPartitions.fromEntries(
            listOf("boot_a.img" to 64L, "boot_b.img" to 64L, "system.img" to 100L)
        )
        assertEquals(listOf("boot", "system"), choices.map { it.key })
        assertEquals(128L, 128L)
        assertTrue(choices.first().critical)
    }

    @Test
    fun bootChainSortsFirstAndModemPoolsLast() {
        val choices = ImportPartitions.fromEntries(
            listOf(
                "modem.img" to 10L,
                "system.img" to 10L,
                "boot.img" to 10L,
                "vendor.img" to 10L,
                "tz.img" to 10L
            )
        )
        assertEquals(listOf("boot", "system", "vendor", "modem", "tz"), choices.map { it.key })
    }

    @Test
    fun privateFirmwareStartsUnchecked() {
        val choices = ImportPartitions.fromEntries(
            listOf("modem.img" to 1L, "boot.img" to 1L, "system.img" to 1L, "tz.img" to 1L)
        )
        assertFalse(choices.first { it.key == "modem" }.selected)
        assertTrue(choices.first { it.key == "modem" }.optional)
        assertTrue(choices.first { it.key == "boot" }.selected)
        assertEquals(setOf("boot", "system"), ImportPartitions.selectedKeys(choices))
    }

    @Test
    fun toggleFlipsOneRowOnly() {
        val choices = ImportPartitions.fromEntries(listOf("boot.img" to 1L, "system.img" to 1L))
        val after = ImportPartitions.toggle(choices, "system")
        assertTrue(after.first { it.key == "boot" }.selected)
        assertFalse(after.first { it.key == "system" }.selected)
    }

    @Test
    fun selectAllUnselectAll() {
        val choices = ImportPartitions.fromEntries(listOf("boot.img" to 1L, "modem.img" to 1L))
        assertEquals(2, ImportPartitions.selectAll(choices, true).count { it.selected })
        assertEquals(0, ImportPartitions.selectAll(choices, false).count { it.selected })
    }

    @Test
    fun guardBlocksEmptySelectionAndWarnsWithoutBootChain() {
        val choices = ImportPartitions.fromEntries(listOf("boot.img" to 1L, "system.img" to 1L))
        assertEquals("至少选一个分区", ImportPartitions.guard(ImportPartitions.selectAll(choices, false)))
        assertNull(ImportPartitions.guard(choices))
        val noBoot = ImportPartitions.toggle(ImportPartitions.toggle(choices, "boot"), "system")
        assertNotNull(ImportPartitions.guard(noBoot))
    }

    @Test
    fun entriesWithoutImagesProduceEmptyList() {
        assertTrue(ImportPartitions.fromEntries(listOf("README.txt" to 10L)).isEmpty())
    }
}