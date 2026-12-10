package com.ortui.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlatformPiecesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun storageSizesReadAsPeopleReadThem() {
        assertEquals("0 KB", StorageGuard.gb(0))
        assertEquals("512 KB", StorageGuard.gb(512L * 1024))
        assertEquals("20 MB", StorageGuard.gb(20L * 1024 * 1024))
        assertEquals("8.0 GB", StorageGuard.gb(8L * 1024 * 1024 * 1024))
    }

    @Test fun sizeWalksTheWholeTree() {
        val dir = tmp.newFolder("root")
        File(dir, "a").writeBytes(ByteArray(1000))
        val sub = File(dir, "sub").apply { mkdirs() }
        File(sub, "b").writeBytes(ByteArray(2000))
        assertEquals(3000L, StorageGuard.sizeOf(dir))
    }

    @Test fun macFirmwareWithoutSepAndDextsIsReportedPieceByPiece() {
        val dir = tmp.newFolder("mac")
        File(dir, "kernelcache").writeBytes(ByteArray(16))
        val contents = MacRuntime.inspect(dir)
        assertTrue(contents.kernelCache != null)
        assertEquals(null, contents.sep)
        assertFalse(contents.hasDriverKit)
        assertFalse(contents.complete)
        assertTrue(contents.notes.any { it.contains("SEP") })
        assertTrue(contents.notes.any { it.contains("DriverKit") })
    }

    @Test fun stageCopiesKernelcacheAndDriverKitAndStillRefusesBoot() {
        val dir = tmp.newFolder("mac2")
        File(dir, "kernelcache").writeBytes(ByteArray(16))
        File(dir, "sep-firmware.t8103.im4p").writeBytes(ByteArray(8))
        File(dir, "AppleSEPManager.dext").writeBytes(ByteArray(4))
        val into = tmp.newFolder("staged")
        val verdict = MacRuntime.stage(dir, into)
        assertTrue(verdict.staged.contains("kernelcache"))
        assertTrue(verdict.staged.any { it.startsWith("DriverKit/") })
        assertTrue(File(into, "kernelcache").exists())
        // The files are staged, the boot is still refused: DriverKit/SEP are no substitute
        // for macOS user space.
        assertFalse(verdict.ok)
        assertTrue(verdict.reason.contains("SEP"))
    }

    @Test fun elfDetectionReadsTheMachineField() {
        val aarch64 = tmp.newFile("linux").apply {
            val header = ByteArray(64)
            header[0] = 0x7F; header[1] = 'E'.code.toByte(); header[2] = 'L'.code.toByte(); header[3] = 'F'.code.toByte()
            header[18] = 183.toByte()  // EM_AARCH64, little endian
            writeBytes(header)
        }
        assertTrue(UmlRuntime.isElf(aarch64))
        assertEquals("aarch64", UmlRuntime.archOf(aarch64))

        val x8664 = tmp.newFile("linux-x86").apply {
            val header = ByteArray(64)
            header[0] = 0x7F; header[1] = 'E'.code.toByte(); header[2] = 'L'.code.toByte(); header[3] = 'F'.code.toByte()
            header[18] = 62.toByte()   // EM_X86_64
            writeBytes(header)
        }
        assertEquals("x86_64", UmlRuntime.archOf(x8664))

        val notElf = tmp.newFile("script").apply { writeText("#!/bin/sh\n") }
        assertFalse(UmlRuntime.isElf(notElf))
    }
}
