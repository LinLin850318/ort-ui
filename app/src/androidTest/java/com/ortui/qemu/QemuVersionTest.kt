package com.ortui.qemu

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the packaged QEMU on a real Android device/emulator and prints the
 * version output as evidence. This is the check that the binaries are valid
 * Android executables for the device ABI, not just valid ELF files.
 */
@RunWith(AndroidJUnit4::class)
class QemuVersionTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun qemuSystemX86_64ReportsVersion() = checkVersion("qemu-system-x86_64")

    @Test
    fun qemuSystemAarch64ReportsVersion() = checkVersion("qemu-system-aarch64")

    @Test
    fun qemuImgReportsVersion() = checkVersion("qemu-img")

    @Test
    fun firmwareAndLibrariesArePackaged() {
        val firmware = QemuRuntime.firmwareStatus(context)
        val libs = context.assets.list("${QemuRuntime.ASSET_ROOT}/lib/${QemuRuntime.primaryAbi}")
            .orEmpty()
        Log.i(TAG, "firmware: ${firmware.files} files, ${firmware.bytes} bytes; libs: ${libs.size}")
        assertTrue("no firmware in APK", firmware.files > 0)
        assertTrue("no QEMU libraries in APK", libs.isNotEmpty())
    }

    private fun checkVersion(name: String) {
        val output = QemuRuntime.run(
            context, name, listOf("--version"), timeoutSeconds = 180
        )
        Log.i(TAG, "$name --version:\n$output")
        println("$name --version:\n$output")
        assertTrue("empty --version output for $name", output.isNotBlank())
    }

    private companion object {
        const val TAG = "QemuVersionTest"
    }
}
