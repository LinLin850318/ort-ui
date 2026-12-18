package com.ortui.qemu

import android.content.Context
import java.io.File

/**
 * Shared QEMU/VNC fixture for instrumentation tests: SeaBIOS boots a tiny
 * hand-written boot sector that prints a message, so the VNC server has a
 * real, non-black framebuffer to send.
 */
object VncTestSupport {

    fun startQemu(
        context: Context,
        name: String,
        log: (String) -> Unit = {}
    ): QemuProcess.Handle {
        val work = File(context.filesDir, name).apply { mkdirs() }
        val bootImage = File(work, "boot.bin")
        bootImage.writeBytes(bootSector())

        val config = QemuConfig(
            name = name,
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
        log("command: ${config.commandLine()}")
        return QemuProcess(context).start(config, object : QemuProcess.Listener {
            override fun onLine(line: String) { log("qemu: $line") }
            override fun onExit(code: Int) { log("qemu exited: $code") }
        })
    }

    /** 16-bit MBR that prints a message through the BIOS and halts. */
    fun bootSector(): ByteArray {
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
}
