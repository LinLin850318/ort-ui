package com.ortui.qemu

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Boots a real Linux kernel (Alpine netboot kernel + initramfs pushed by CI)
 * and captures what QEMU sends over VNC.
 */
@RunWith(AndroidJUnit4::class)
class QemuLinuxSmokeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun alpineNetbootShowsLinuxConsole() {
        val alpine = File(context.filesDir, "alpine").apply { mkdirs() }
        val kernel = File(alpine, "vmlinuz-lts")
        val initrd = File(alpine, "initramfs-lts")
        val prepared = runCatching {
            fetch(NETBOOT + "vmlinuz-lts", kernel)
            fetch(NETBOOT + "initramfs-lts", initrd)
        }.isSuccess
        assumeTrue(
            "Alpine netboot files unavailable (no local copy, download failed)",
            prepared && kernel.isFile && initrd.isFile
        )

        val work = File(context.filesDir, "linux-smoke").apply { mkdirs() }
        val config = QemuConfig(
            name = "linux-smoke",
            systemBinary = "qemu-system-x86_64",
            machine = "pc",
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
            kernel = kernel,
            initrd = initrd,
            kernelAppend = "console=tty0"
        )
        Log.i(TAG, "command: ${config.commandLine()}")
        val qemu = QemuProcess(context).start(config, object : QemuProcess.Listener {
            override fun onLine(line: String) {
                Log.i(TAG, "qemu: $line")
            }

            override fun onExit(code: Int) {
                Log.i(TAG, "qemu exited: $code")
            }
        })

        try {
            val frame = FrameBuffer()
            val updates = java.util.concurrent.atomic.AtomicInteger(0)
            val client = RfbClient("127.0.0.1", config.vncPort)
            client.start(object : RfbClient.Listener {
                override fun onFramebuffer(width: Int, height: Int) = frame.resize(width, height)

                override fun onPixels(x: Int, y: Int, width: Int, height: Int, argb: IntArray) {
                    frame.update(x, y, width, height, argb)
                    updates.incrementAndGet()
                }

                override fun onCopyRect(
                    x: Int, y: Int, width: Int, height: Int, srcX: Int, srcY: Int
                ) {
                    frame.copyRect(x, y, width, height, srcX, srcY)
                    updates.incrementAndGet()
                }

                override fun onDesktopSize(width: Int, height: Int) = frame.resize(width, height)

                override fun onDisconnected(reason: String) {
                    Log.w(TAG, "VNC disconnected: $reason")
                }
            })

            // Let the kernel print its boot log: at least 20 screen updates.
            val deadline = System.currentTimeMillis() + 300_000
            while (updates.get() < 20 && System.currentTimeMillis() < deadline) {
                Thread.sleep(1000)
            }
            val bitmap = frame.bitmap
            assertTrue("no framebuffer received", bitmap != null)
            assertTrue("Linux console did not update the screen (updates=${updates.get()})", updates.get() > 0)

            val screenshot = File(context.getExternalFilesDir(null), "linux-vnc.png")
            FileOutputStream(screenshot).use {
                bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            Log.i(TAG, "screenshot ${screenshot.absolutePath} ${frame.width}x${frame.height} updates=${updates.get()}")
            client.stop()
        } finally {
            qemu.stop()
        }
    }

    /** Downloads a file unless it is already there. */
    private fun fetch(url: String, dest: File) {
        if (dest.isFile && dest.length() > 0) return
        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 120_000
        connection.instanceFollowRedirects = true
        connection.inputStream.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
        connection.disconnect()
    }

    private companion object {
        const val TAG = "QemuLinuxSmokeTest"
        const val NETBOOT =
            "https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/x86_64/netboot/"
    }
}
