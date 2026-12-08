package com.ortui.qemu

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end VNC evidence on the emulator: QEMU boots SeaBIOS plus a tiny
 * hand-written boot sector, the app's own RFB client receives the framebuffer
 * and the picture is written to the external files dir for CI to pull.
 */
@RunWith(AndroidJUnit4::class)
class QemuVncSmokeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun vncShowsTheGuestScreen() {
        val work = File(context.filesDir, "vnc-smoke").apply { mkdirs() }
        val bootImage = File(work, "boot.bin")
        bootImage.writeBytes(bootSector())

        val config = QemuConfig(
            name = "vnc-smoke",
            systemBinary = "qemu-system-x86_64",
            machine = "q35",
            cpu = "max",
            memoryMb = 512,
            cpus = 2,
            vncPort = QemuConfig.freePort(),
            disk = null,
            diskFormat = "raw",
            iso = null,
            dataDir = QemuLocator.dataDir(context),
            serialLog = File(work, "serial.log"),
            bootFromCd = false,
            extraArgs = listOf(
                "-drive", "file=${bootImage.absolutePath},if=ide,format=raw",
                "-boot", "c"
            )
        )
        Log.i(TAG, "command: ${config.commandLine()}")
        val qemu = QemuProcess(context).start(config, object : QemuProcess.Listener {
            override fun onLine(line: String) { Log.i(TAG, "qemu: $line") }
            override fun onExit(code: Int) { Log.i(TAG, "qemu exited: $code") }
        })

        try {
            val frame = FrameBuffer()
            val received = AtomicBoolean(false)
            val client = RfbClient("127.0.0.1", config.vncPort)
            client.start(object : RfbClient.Listener {
                override fun onFramebuffer(width: Int, height: Int) = frame.resize(width, height)

                override fun onPixels(x: Int, y: Int, width: Int, height: Int, argb: IntArray) {
                    frame.update(x, y, width, height, argb)
                    received.set(true)
                }

                override fun onCopyRect(
                    x: Int, y: Int, width: Int, height: Int, srcX: Int, srcY: Int
                ) {
                    frame.copyRect(x, y, width, height, srcX, srcY)
                    received.set(true)
                }

                override fun onDesktopSize(width: Int, height: Int) = frame.resize(width, height)

                override fun onDisconnected(reason: String) {
                    Log.w(TAG, "VNC disconnected: $reason")
                }
            })

            val deadline = System.currentTimeMillis() + 300_000
            while (
                (!received.get() || frame.version < 3 || frame.brightPixels() == 0) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(500)
            }
            val bitmap = frame.bitmap
            assertTrue("no framebuffer received", bitmap != null)
            assertTrue("VNC did not deliver pixels", received.get())
            assertTrue(
                "VNC delivered only black pixels (updates=${frame.version}, " +
                    "${frame.width}x${frame.height}, bright=${frame.brightPixels()})",
                frame.brightPixels() > 0
            )

            val screenshot = File(context.getExternalFilesDir(null), "vnc-smoke.png")
            screenshot.parentFile?.mkdirs()
            FileOutputStream(screenshot).use {
                bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            Log.i(TAG, "screenshot ${screenshot.absolutePath} ${frame.width}x${frame.height}")
            client.stop()
        } finally {
            qemu.stop()
        }
    }

    /** 16-bit MBR that prints a message through the BIOS and halts. */
    private fun bootSector(): ByteArray {
        val code = byteArrayOf(
            0xBE.toByte(), 0x11, 0x7C, // mov si, 0x7c11
            0xAC.toByte(), // lodsb
            0x84.toByte(), 0xC0.toByte(), // test al, al
            0x74, 0x06, // jz halt
            0xB4.toByte(), 0x0E, // mov ah, 0x0e
            0xCD.toByte(), 0x10, // int 0x10
            0xEB.toByte(), 0xF5.toByte(), // jmp next char
            0xF4.toByte(), // halt: hlt
            0xEB.toByte(), 0xFD.toByte() // jmp halt
        )
        val image = ByteArray(512)
        code.copyInto(image)
        "ORT-UI QEMU VNC OK".toByteArray(Charsets.US_ASCII).copyInto(image, 0x11)
        image[510] = 0x55
        image[511] = 0xAA.toByte()
        return image
    }

    private companion object {
        const val TAG = "QemuVncSmokeTest"
    }
}
