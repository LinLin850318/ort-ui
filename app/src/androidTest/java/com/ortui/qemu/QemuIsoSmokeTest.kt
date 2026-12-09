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
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CI 的自由 ISO 管线：下载一张公开的 TinyCore Linux ISO，走与用户导入相同的
 * QemuConfig/QemuProcess/RfbClient 路径，要求 VNC 至少收到一张非全黑画面。
 *
 * Windows 桌面不在这里自动下载：Windows ISO 需要用户自备版权镜像；同一管线
 * 只需把 iso 换成用户文件即可，UI 已标注“Windows 需自备原版 ISO”。
 */
@RunWith(AndroidJUnit4::class)
class QemuIsoSmokeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun publicIsoBootsAndVncIsNotBlack() {
        val iso = File(context.filesDir, "iso/TinyCore.iso").apply { parentFile?.mkdirs() }
        val downloaded = runCatching { fetch(ISO_URL, iso) }.isSuccess
        assumeTrue("公开 ISO 下载失败（CI 无网络或镜像源不可用）", downloaded && iso.length() > 1_000_000)

        val work = File(context.filesDir, "iso-smoke").apply { mkdirs() }
        val config = QemuConfig(
            name = "iso-smoke",
            systemBinary = "qemu-system-x86_64",
            machine = "pc",
            cpu = "max",
            memoryMb = 512,
            cpus = 2,
            vncPort = QemuConfig.freePort(),
            disk = null,
            diskFormat = "raw",
            iso = iso,
            dataDir = QemuLocator.dataDir(context),
            serialLog = File(work, "serial.log"),
            bootFromCd = true,
            experimentalNote = "自由 ISO 管线（TinyCore）"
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
                override fun onDisconnected(reason: String) { Log.w(TAG, "VNC: $reason") }
            })

            val deadline = System.currentTimeMillis() + 300_000
            while (
                (!received.get() || frame.brightPixels() == 0) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(1000)
            }
            assertTrue("ISO 启动后没有收到 VNC 像素", received.get())
            assertTrue(
                "ISO 启动后 VNC 仍是全黑（${frame.width}x${frame.height}）",
                frame.brightPixels() > 0
            )
            val screenshot = File(context.getExternalFilesDir(null), "iso-smoke.png")
            FileOutputStream(screenshot).use {
                frame.bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            Log.i(TAG, "screenshot=${screenshot.absolutePath}")
            client.stop()
        } finally {
            qemu.stop()
        }
    }

    private fun fetch(url: String, dest: File) {
        if (dest.isFile && dest.length() > 1_000_000) return
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 180_000
        connection.instanceFollowRedirects = true
        connection.inputStream.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        }
        connection.disconnect()
    }

    private companion object {
        const val TAG = "QemuIsoSmokeTest"
        const val ISO_URL =
            "https://tinycorelinux.net/15.x/x86/release/TinyCore-15.0.iso"
    }
}
