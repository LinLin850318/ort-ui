package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QmpSnapshotsTest {

    @Test
    fun reads_names_from_hmp_table() {
        val text = """
            List of snapshots present on all disks:
            ID        TAG                     VM SIZE                DATE       VM CLOCK
            --        ort-1700000000          61M 2024-05-01 12:00:00   00:00:12.345
            1         before-flash            58M 2024-05-01 12:10:00   00:00:03.100
        """.trimIndent()
        assertEquals(listOf("ort-1700000000", "before-flash"), QmpSnapshots.parse(text))
    }

    @Test
    fun empty_when_nothing_saved() {
        assertTrue(
            QmpSnapshots.parse(
                "List of snapshots present on all disks:\nID        TAG                     VM SIZE                DATE       VM CLOCK"
            ).isEmpty()
        )
        assertTrue(QmpSnapshots.parse("").isEmpty())
    }

    @Test
    fun dedupes_repeated_entries_from_multiple_disks() {
        val text = "List of snapshots present on all disks:\n" +
            "--        ort-1   61M 2024\n" +
            "--        ort-1   61M 2024\n" +
            "--        ort-2   62M 2024"
        assertEquals(listOf("ort-1", "ort-2"), QmpSnapshots.parse(text))
    }
}
