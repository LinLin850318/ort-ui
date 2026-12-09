package com.ortui.qemu

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PC / Windows 代码路径的端到端证据：
 *  1. qemu-img 真的创建 VHD、转换成 qcow2 并读回格式；
 *  2. 一个可引导 ISO 通过 [QemuConfig.fromImage] 的 PC 路径启动（自动建安装盘、
 *     -cdrom、-boot d、IDE 磁盘、USB tablet、std VGA），并由应用自己的 RFB
 *     客户端收到非全黑画面。
 *
 * ISO 由 CI 用 scripts/qemu/make-pc-test-iso.py 生成后推到外部文件目录。
 */
@RunWith(AndroidJUnit4::class)
class QemuPcPipelineTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun qemuImgCreatesVhdAndConvertsItToQcow2() {
        val work = File(context.filesDir, "pc-vhd").apply { deleteRecursively(); mkdirs() }
        val vhd = File(work, "disk.vhd")
        QemuRuntime.run(
            context, "qemu-img",
            listOf("create", "-f", "vpc", vhd.absolutePath, "64M"),
            timeoutSeconds = 120
        )
        assertTrue("VHD was not created", vhd.isFile && vhd.length() > 0)

        val plan = PcDiskPlanner.plan("vhd", hasIso = false, windows = false)
        assertEquals(PcDiskAction.CONVERT_TO_QCOW2, plan.action)
        val qcow2 = File(work, "disk.qcow2")
        QemuRuntime.run(context, "qemu-img", plan.convertArgs(vhd, qcow2), timeoutSeconds = 300)
        assertTrue("converted qcow2 is empty", qcow2.isFile && qcow2.length() > 0)

        val info = QemuRuntime.run(context, "qemu-img", listOf("info", qcow2.absolutePath))
        Log.i(TAG, "qemu-img info:\n$info")
        assertTrue("expected qcow2 in:\n$info", info.contains("qcow2"))
    }

    @Test
    fun windowsIsoIsDetectedAndConfiguredAsExperimentalPc() {
        val iso = File(context.getExternalFilesDir(null), "pc/win.iso")
        assumeTrue("Windows-layout test ISO was not pushed", iso.isFile)
        val info = IsoInspector.inspect(iso)
        assertNotNull("Windows-layout ISO is not ISO9660", info)
        val isoInfo = info!!
        assertEquals(PcGuestKind.WINDOWS, isoInfo.guest)
        assertTrue(isoInfo.windowsSetup)

        val dir = File(context.filesDir, "windows-iso-library").apply { deleteRecursively(); mkdirs() }
        val isoCopy = File(dir, "disk.iso")
        iso.copyTo(isoCopy, overwrite = true)
        val image = SystemImage(
            id = "windows-pipeline",
            name = "Windows pipeline",
            kind = ImageKind.WINDOWS,
            arch = "x86_64",
            format = "iso",
            sizeBytes = isoCopy.length(),
            sha256 = "",
            importedAt = 0L,
            dir = dir.absolutePath,
            bootDisk = "disk.iso",
            files = listOf("disk.iso"),
            bootable = true,
            note = ""
        )

        val config = QemuConfig.fromImage(context, image).copy(
            dataDir = QemuLocator.dataDir(context),
            memoryMb = 2048,
            cpus = 2
        )
        Log.i(TAG, "windows command: ${config.commandLine()}")
        assertEquals(PcGuestKind.WINDOWS, config.guestKind)
        assertTrue("Windows should use localtime RTC", config.rtcLocalTime)
        assertEquals(QemuConfig.WINDOWS_EXPERIMENTAL_NOTE, config.experimentalNote)
        assertNotNull("ISO should be attached", config.iso)
        assertNotNull("Windows install disk should be created", config.disk)
        assertEquals("32G", PcDiskPlanner.plan(null, hasIso = true, windows = true).createArgs(config.disk!!).last())
        val args = config.args()
        assertEquals("base=localtime", args[args.indexOf("-rtc") + 1])
        assertEquals("d", args[args.indexOf("-boot") + 1])
    }

    @Test
    fun pcIsoBootsThroughThePcPathAndShowsVncFrame() {
        val iso = File(context.getExternalFilesDir(null), "pc/pc.iso")
        assumeTrue("PC test ISO was not pushed", iso.isFile)
        assertNotNull("test ISO is not ISO9660", IsoInspector.inspect(iso))

        // 与真实导入相同的库目录结构：一个 ISO 文件，没有磁盘。
        val dir = File(context.filesDir, "pc-iso-library").apply { deleteRecursively(); mkdirs() }
        val isoCopy = File(dir, "disk.iso")
        iso.copyTo(isoCopy, overwrite = true)
        val image = SystemImage(
            id = "pc-pipeline",
            name = "PC pipeline",
            kind = ImageKind.PC,
            arch = "x86_64",
            format = "iso",
            sizeBytes = isoCopy.length(),
            sha256 = "",
            importedAt = 0L,
            dir = dir.absolutePath,
            bootDisk = "disk.iso",
            files = listOf("disk.iso"),
            bootable = true,
            note = ""
        )

        val config = QemuConfig.fromImage(context, image).copy(
            dataDir = QemuLocator.dataDir(context),
            memoryMb = 512,
            cpus = 2
        )
        Log.i(TAG, "command: ${config.commandLine()}")
        assertNotNull("ISO should be attached as a CD-ROM", config.iso)
        assertNotNull("a fresh install disk should be created", config.disk)
        assertEquals("qcow2", config.diskFormat)
        assertTrue("boot order should start from the CD", config.bootFromCd)
        val args = config.args()
        assertEquals(isoCopy.absolutePath, args[args.indexOf("-cdrom") + 1])
        assertEquals("d", args[args.indexOf("-boot") + 1])
        assertEquals("ide", args[args.indexOf("-drive") + 1].substringAfter("if=").substringBefore(","))
        assertEquals("std", args[args.indexOf("-vga") + 1])
        assertTrue(args.contains("qemu-xhci"))
        assertTrue(args.contains("usb-tablet"))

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

            val deadline = System.currentTimeMillis() + 480_000
            while (
                (!received.get() || frame.brightPixels() == 0) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(500)
            }
            val bitmap = frame.bitmap
            assertTrue("no framebuffer received", bitmap != null)
            assertTrue(
                "VNC delivered only black pixels (${frame.width}x${frame.height})",
                frame.brightPixels() > 0
            )

            val screenshot = File(context.getExternalFilesDir(null), "pc-vnc.png")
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
        const val TAG = "QemuPcPipelineTest"
    }
}
