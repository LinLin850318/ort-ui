package com.ortui.qemu

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class QemuRuntimeCopyTest {

    private fun tempDir(): File = Files.createTempDirectory("qemu-copy").toFile()

    @Test
    fun `copies stream into destination and leaves no temp file`() {
        val dir = tempDir()
        try {
            val dest = File(dir, "libasound.so")
            copyToFile(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), dest)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), dest.readBytes())
            assertEquals(listOf("libasound.so"), dir.list()?.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `overwrites an existing destination`() {
        val dir = tempDir()
        try {
            val dest = File(dir, "libc++_shared.so")
            dest.writeBytes(byteArrayOf(9, 9, 9, 9, 9))
            copyToFile(ByteArrayInputStream(byteArrayOf(7, 7)), dest)
            assertArrayEquals(byteArrayOf(7, 7), dest.readBytes())
            assertEquals(listOf("libc++_shared.so"), dir.list()?.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `creates missing parent directories`() {
        val dir = tempDir()
        try {
            val dest = File(dir, "nested/deeper/libqemu-img.so")
            copyToFile(ByteArrayInputStream(byteArrayOf(42)), dest)
            assertArrayEquals(byteArrayOf(42), dest.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `empty stream still creates the destination`() {
        val dir = tempDir()
        try {
            val dest = File(dir, "empty.so")
            copyToFile(ByteArrayInputStream(ByteArray(0)), dest)
            assertEquals(0L, dest.length())
        } finally {
            dir.deleteRecursively()
        }
    }
}
