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
        val qemu = VncTestSupport.startQemu(context, "vnc-smoke") { Log.i(TAG, it) }

        try {
            val frame = FrameBuffer()
            val received = AtomicBoolean(false)
            val client = RfbClient("127.0.0.1", qemu.port)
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

    private companion object {
        const val TAG = "QemuVncSmokeTest"
    }
}
