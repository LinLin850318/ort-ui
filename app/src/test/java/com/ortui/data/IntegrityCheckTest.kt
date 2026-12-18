package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IntegrityCheckTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun certificate_comparison_ignores_separators_and_case() {
        val expected = IntegrityCheck.RELEASE_CERT_SHA256
        assertTrue(IntegrityCheck.sameCert(expected))
        assertTrue(IntegrityCheck.sameCert(expected.lowercase().replace(":", "")))
        assertTrue(IntegrityCheck.sameCert(" " + expected.replace(":", " ") + " "))
        assertFalse(IntegrityCheck.sameCert(expected.dropLast(2) + "00"))
        assertFalse(IntegrityCheck.sameCert(null))
    }

    @Test
    fun digest_is_printed_like_apksigner() {
        val digest = IntegrityCheck.sha256("ORT-UI".toByteArray())
        val text = IntegrityCheck.hex(digest)
        assertEquals(32, text.split(":").size)
        assertTrue(text.all { it.isDigit() || (it in 'A'..'F') || it == ':' })
    }

    @Test
    fun guest_root_needs_launchd_springboard_and_a_version_file() {
        val root = File(temp.root, "root")
        File(root, "sbin").mkdirs()
        File(root, "sbin/launchd").writeText("x")
        File(root, "System/Library/CoreServices").mkdirs()
        File(root, "System/Library/CoreServices/SystemVersion.plist").writeText("x")

        val partial = IntegrityCheck.guestRoot(temp.root)
        assertFalse(partial.first)
        assertTrue(partial.second.contains("SpringBoard"))

        File(root, "System/Library/CoreServices/SpringBoard.app").mkdirs()
        File(root, "System/Library/CoreServices/SpringBoard.app/SpringBoard").writeText("x")
        val complete = IntegrityCheck.guestRoot(temp.root)
        assertTrue(complete.first)
    }

    @Test
    fun a_missing_root_is_reported_as_not_installed() {
        val result = IntegrityCheck.guestRoot(temp.root)
        assertFalse(result.first)
        assertTrue(result.second.contains("尚未安装"))
    }

    @Test
    fun report_fails_when_one_item_fails() {
        val report = IntegrityCheck.Report(
            listOf(
                IntegrityCheck.Item("a", true, ""),
                IntegrityCheck.Item("b", false, "")
            )
        )
        assertFalse(report.ok)
        assertEquals(listOf("b"), report.failed.map { it.label })
        assertTrue(report.line().contains("b"))
    }
}