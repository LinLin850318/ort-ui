package com.ortui.qemu

import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 16 KB page size 证据：读取设备真实页大小，并把 APK 里全部 QEMU 可执行文件
 * 与解包出的共享库逐个做 ELF LOAD 对齐检查。在 16 KB 模拟器镜像
 * （google_apis_ps16k）上运行时，这就是「这些库能否被加载」的直接证明。
 */
@RunWith(AndroidJUnit4::class)
class PageSizeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun devicePageSizeMatchesEveryPackagedElf() {
        val page = Os.sysconf(OsConstants._SC_PAGESIZE)
        Log.i(TAG, "device page size: $page")
        assertEquals("QemuRuntime.pageSize() disagrees with Os.sysconf", page, QemuRuntime.pageSize())

        val libraries = QemuRuntime.prepareLibraries(context)
        val files = buildList {
            QemuRuntime.executableNames().forEach { name ->
                QemuRuntime.binary(context, name)?.let { add(it) }
            }
            libraries.listFiles()?.filter { it.isFile }?.forEach { add(it) }
        }
        Log.i(TAG, "checking ${files.size} ELF files against $page-byte pages")
        assertTrue("expected the QEMU runtime to be unpacked", files.size > 10)

        val bad = files.mapNotNull { file ->
            val check = ElfAlignmentChecker.check(file)
            if (!check.isElf || check.compatibleWith(page)) null else "${file.name}: ${check.describe()}"
        }
        assertTrue(
            "ELF files incompatible with $page-byte pages:\n${bad.joinToString("\n")}",
            bad.isEmpty()
        )

        // Even on a 4 KB device, prove the shipped files would load on 16 KB.
        val bad16k = files.mapNotNull { file ->
            val check = ElfAlignmentChecker.check(file)
            if (!check.isElf || check.compatibleWith(ElfAlignmentChecker.PAGE_16K)) null
            else "${file.name}: ${check.describe()}"
        }
        assertTrue(
            "ELF files incompatible with 16 KB pages:\n${bad16k.joinToString("\n")}",
            bad16k.isEmpty()
        )
    }

    private companion object {
        const val TAG = "PageSizeTest"
    }
}
