package com.ortui.qemu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ElfAlignmentTest {

    /** Minimal ELF64 with the given PT_LOAD segments: (offset, vaddr, align). */
    private fun elf64(loads: List<Triple<Long, Long, Long>>): File {
        val headerSize = 64
        val phSize = 56
        val data = ByteArray(headerSize + loads.size * phSize)
        data[0] = 0x7F
        data[1] = 'E'.code.toByte()
        data[2] = 'L'.code.toByte()
        data[3] = 'F'.code.toByte()
        data[4] = 2 // ELF64
        data[5] = 1 // little endian
        fun putLong(offset: Int, value: Long) {
            for (i in 0 until 8) {
                data[offset + i] = ((value ushr (8 * i)) and 0xFF).toByte()
            }
        }
        fun putShort(offset: Int, value: Int) {
            data[offset] = (value and 0xFF).toByte()
            data[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }
        putLong(32, headerSize.toLong()) // e_phoff
        putShort(54, phSize)            // e_phentsize
        putShort(56, loads.size)        // e_phnum
        loads.forEachIndexed { index, (offset, vaddr, align) ->
            val base = headerSize + index * phSize
            for (i in 0 until 4) data[base + i] = if (i == 0) 1 else 0 // PT_LOAD
            putLong(base + 8, offset)
            putLong(base + 16, vaddr)
            putLong(base + 32, 4096) // p_filesz
            putLong(base + 40, 4096) // p_memsz
            putLong(base + 48, align)
        }
        val file = Files.createTempFile("elf-align", ".so").toFile()
        file.writeBytes(data)
        return file
    }

    @Test
    fun `16 KB aligned ELF is compatible with 16 KB pages`() {
        val file = elf64(
            listOf(
                Triple(0L, 0L, 0x4000L),
                Triple(0x1A6FA0L, 0x1AAFA0L, 0x4000L),
                Triple(0x1AE790L, 0x1B6790L, 0x4000L)
            )
        )
        try {
            val check = ElfAlignmentChecker.check(file)
            assertTrue(check.isElf)
            assertTrue(check.is64Bit)
            assertEquals(0x4000L, check.minimumAlignment)
            assertTrue(check.offsetsCongruent)
            assertTrue(check.compatibleWith(ElfAlignmentChecker.PAGE_16K))
            assertTrue(check.compatibleWith(ElfAlignmentChecker.PAGE_4K))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `4 KB aligned ELF is not compatible with 16 KB pages`() {
        val file = elf64(listOf(Triple(0L, 0L, 0x1000L), Triple(0x2000L, 0x2000L, 0x1000L)))
        try {
            val check = ElfAlignmentChecker.check(file)
            assertEquals(0x1000L, check.minimumAlignment)
            assertTrue(check.compatibleWith(ElfAlignmentChecker.PAGE_4K))
            assertFalse(check.compatibleWith(ElfAlignmentChecker.PAGE_16K))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `non congruent offsets are rejected`() {
        val file = elf64(listOf(Triple(0x1000L, 0x6000L, 0x4000L)))
        try {
            val check = ElfAlignmentChecker.check(file)
            assertEquals(0x4000L, check.minimumAlignment)
            assertFalse(check.offsetsCongruent)
            assertFalse(check.compatibleWith(ElfAlignmentChecker.PAGE_16K))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `non ELF file is reported as such`() {
        val file = Files.createTempFile("not-elf", ".bin").toFile()
        file.writeBytes(ByteArray(128))
        try {
            val check = ElfAlignmentChecker.check(file)
            assertFalse(check.isElf)
            assertFalse(check.compatibleWith(ElfAlignmentChecker.PAGE_4K))
            assertEquals("不是 ELF", check.describe())
        } finally {
            file.delete()
        }
    }
}
