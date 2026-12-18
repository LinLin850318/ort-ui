// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * The user space ORT-UI owns, from init to the console.
 *
 * A UML kernel boots into whatever `/init` it finds. Here that file, the run levels, the
 * service table and the console are ours: [build] writes a complete root skeleton (init,
 * rcS, services, passwd/group, hostname, resolv.conf, fstab, /proc /sys /dev /tmp), and
 * [Session] attaches a terminal to the kernel's stdio so commands typed in the console run
 * inside the machine, not on the phone.
 *
 * The skeleton deliberately carries no binaries: a static shell or toybox is put in
 * `userland/bin/toybox` by the user (Termux's is statically linked and works), and [build]
 * links the usual commands to it. Without it, [probe] says so instead of booting to a
 * kernel panic on a missing /init interpreter.
 */
object Userland {

    data class Probe(val kernel: Boolean, val rootfs: Boolean, val shell: Boolean, val notes: List<String>) {
        val ready: Boolean get() = kernel && rootfs && shell
        val summary: String get() = when {
            ready -> "内核 / 根文件系统 / shell 就绪"
            else -> notes.joinToString("；").ifBlank { "缺少组件" }
        }
    }

    fun home(context: Context): File = File(context.filesDir, "userland").apply { mkdirs() }

    fun kernel(context: Context): File = File(home(context), "kernel")

    fun rootfs(context: Context): File = File(home(context), "rootfs")

    fun toybox(context: Context): File = File(home(context), "bin/toybox")

    private val commands = listOf(
        "sh", "ls", "cat", "echo", "mount", "umount", "ps", "kill", "sleep", "grep", "sed",
        "awk", "cp", "mv", "rm", "mkdir", "ln", "chmod", "chown", "df", "free", "uname",
        "dmesg", "ip", "ifconfig", "route", "ping", "vi", "less", "head", "tail", "wc",
        "sort", "uniq", "find", "tar", "gzip", "gunzip", "date", "hostname", "id", "whoami"
    )

    fun probe(context: Context): Probe {
        val notes = mutableListOf<String>()
        val k = kernel(context)
        val hasKernel = k.isFile && UmlRuntime.isElf(k) && UmlRuntime.archOf(k) == "aarch64"
        if (!hasKernel) notes += "缺少 aarch64 UML 内核（${k.path}）"
        val r = rootfs(context)
        if (!File(r, "init").isFile) notes += "根文件系统尚未生成"
        val shell = toybox(context).isFile
        if (!shell) notes += "缺少静态 shell/toybox（放 ${toybox(context).path}）"
        return Probe(hasKernel, File(r, "init").isFile, shell, notes)
    }

    /**
     * Brings the device space up to what this app can produce by itself: the directory tree,
     * the init, and the service scripts. Kernel and toybox are real binaries this app cannot
     * synthesise, so they stay reported with their exact paths instead of a vague failure.
     * Idempotent, cheap when already built.
     */
    fun ensure(context: Context, hostname: String = "ort-uml"): Probe {
        if (!File(rootfs(context), "init").isFile) build(context, hostname)
        return probe(context)
    }

    /** Writes the skeleton; safe to call again, it only replaces files it owns. */
    fun build(context: Context, hostname: String = "ort-uml", services: List<String> = emptyList()): File {
        val root = rootfs(context)
        listOf("etc/init.d", "etc/ort", "dev", "proc", "sys", "tmp", "root", "var/log", "bin", "sbin")
            .forEach { File(root, it).mkdirs() }

        File(root, "init").apply {
            writeText(
                """
                #!/bin/sh
                # ORT-UI user space: the first process of the machine.
                export PATH=/bin:/sbin:/usr/bin:/usr/sbin
                mount -t proc proc /proc
                mount -t sysfs sysfs /sys
                mount -t devtmpfs devtmpfs /dev 2>/dev/null
                mount -t tmpfs tmpfs /tmp
                [ -f /etc/hostname ] && hostname -F /etc/hostname 2>/dev/null
                for script in /etc/init.d/S*; do
                    [ -x "${'$'}script" ] && "${'$'}script" &
                done
                echo "ORT-UI user space up: ${'$'}(uname -a 2>/dev/null)"
                exec /bin/sh
                """.trimIndent() + "\n"
            )
            setExecutable(true, false)
        }

        File(root, "etc/init.d/rcS").apply {
            writeText(
                """
                #!/bin/sh
                # Runs after the mounts in /init; services live in /etc/ort/services.
                while read -r name command; do
                    case "${'$'}name" in ''|\#*) continue ;; esac
                    "${'$'}command" &
                    echo "[ort] started ${'$'}name"
                done < /etc/ort/services
                """.trimIndent() + "\n"
            )
            setExecutable(true, false)
        }

        File(root, "etc/ort/services").writeText(
            buildString {
                appendLine("# name command — started by rcS, in this order")
                services.forEach { appendLine(it) }
            }
        )
        File(root, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/sh\nnobody:x:65534:65534:nobody:/:/bin/false\n"
        )
        File(root, "etc/group").writeText("root:x:0:\nnogroup:x:65534:\n")
        File(root, "etc/hostname").writeText("$hostname\n")
        File(root, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n127.0.1.1 $hostname\n")
        File(root, "etc/resolv.conf").writeText("nameserver 10.0.2.3\nnameserver 1.1.1.1\n")
        File(root, "etc/fstab").writeText(
            "proc /proc proc defaults 0 0\nsysfs /sys sysfs defaults 0 0\nnone /tmp tmpfs defaults 0 0\n"
        )
        File(root, "etc/motd").writeText("ORT-UI user space · $hostname\n")

        val shell = toybox(context)
        if (shell.isFile) {
            commands.forEach { name ->
                val link = File(root, "bin/$name")
                if (!link.exists()) runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get("/bin/toybox")) }
            }
        }
        return root
    }

    /** Installs a static toybox/shell (e.g. copied from Termux) and links the commands. */
    fun adoptShell(context: Context, source: File): String {
        if (!source.isFile) return "找不到 ${source.name}"
        val target = toybox(context)
        target.parentFile?.mkdirs()
        runCatching { source.copyTo(target, overwrite = true) }.getOrElse { return "无法复制：${it.message}" }
        target.setExecutable(true, false)
        build(context)
        return "shell 已置入 ${target.path}"
    }

    /**
     * A console on the kernel's stdio. UML prints to stdout and reads commands from stdin
     * when started with `con0=fd:0,fd:1`, so no extra channel is needed.
     */
    class Session internal constructor(
        private val process: Process,
        private val log: File
    ) {
        private val output = StringBuilder()
        private val listeners = mutableListOf<(String) -> Unit>()

        val running: Boolean get() = process.isAlive

        internal fun pump(input: InputStream) {
            Thread({
                val buffer = ByteArray(4096)
                runCatching {
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        val text = String(buffer, 0, n)
                        synchronized(output) {
                            output.append(text)
                            if (output.length > 200_000) output.delete(0, output.length - 150_000)
                        }
                        log.appendText(text)
                        synchronized(listeners) { listeners.toList() }.forEach { it(text) }
                    }
                }
            }, "uml-console").apply { isDaemon = true }.start()
        }

        fun onOutput(listener: (String) -> Unit) {
            synchronized(listeners) { listeners += listener }
        }

        fun tail(lines: Int = 40): String = synchronized(output) {
            output.lines().takeLast(lines).joinToString("\n")
        }

        fun write(command: String): Boolean = runCatching {
            val stdin: OutputStream = process.outputStream
            stdin.write((command + "\n").toByteArray())
            stdin.flush()
            true
        }.getOrDefault(false)

        fun stop() {
            runCatching { process.outputStream.write("poweroff\n".toByteArray()) }
            runCatching { process.destroy() }
        }
    }

    /** Starts the machine: our rootfs, our init, our console. */
    fun start(context: Context, memoryMb: Int = 1024): Pair<Session?, String> {
        val probe = probe(context)
        if (!probe.ready) return null to probe.summary
        val kernel = kernel(context)
        val root = rootfs(context)
        val args = listOf(
            kernel.path,
            "mem=${memoryMb}M",
            "rootfstype=hostfs",
            "root=${root.path}",
            "rw",
            "init=/init",
            "con0=fd:0,fd:1",
            "ssl=null"
        )
        val log = File(home(context), "console.log").apply { writeText("") }
        val process = runCatching {
            ProcessBuilder(args)
                .redirectErrorStream(true)
                .directory(home(context))
                .start()
        }.getOrElse { return null to "无法启动内核：${it.message}" }
        val session = Session(process, log)
        session.pump(process.inputStream)
        return session to "已启动"
    }
}
