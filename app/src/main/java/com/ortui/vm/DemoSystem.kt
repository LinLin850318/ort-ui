package com.ortui.vm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * MoYun OS 演示系统（容器路线，不需要 root、不需要 KVM）
 *
 * 流程：assets 里的 60 MB ext4 system.img（xz 前的原始盘，zip 压缩）
 *   → 解到 files/moyun/system.img
 *   → imgfs-arm64 直接解 ext4 到 files/moyun/root
 *   → 跑 root 里的静态 aarch64 binary mocomp，用 --out 出单帧 PPM
 *   → 转成 Bitmap 交给界面显示
 *
 * 走的是宿主内核直接跑客机用户态，不模拟 CPU。
 */
object DemoSystem {
    private const val ZIP = "moyun/system.zip"
    private const val IMG = "system.img"

    fun baseDir(context: Context): File = File(context.filesDir, "moyun").apply { mkdirs() }
    fun rootDir(context: Context): File = File(baseDir(context), "root")
    private fun imageFile(context: Context): File = File(baseDir(context), IMG)

    /** 解出 system.img（只做一次） */
    fun ensureImage(context: Context, log: (String) -> Unit = {}): File {
        val img = imageFile(context)
        if (img.isFile && img.length() > 40L * 1024 * 1024) return img
        log("解出内置系统盘 system.img …")
        val tmp = File(img.absolutePath + ".part")
        context.assets.open(ZIP).use { raw ->
            ZipInputStream(raw).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && !entry.name.endsWith(".img")) {
                    entry = zip.nextEntry
                }
                if (entry == null) error("压缩包里没有 img")
                FileOutputStream(tmp).use { out -> zip.copyTo(out, 1 shl 20) }
            }
        }
        if (tmp.length() == 0L) error("内置系统盘解压失败")
        tmp.renameTo(img)
        log("system.img ${img.length() / 1048576} MB")
        return img
    }

    /** 把 ext4 里的 /system 树解到 root/（只做一次） */
    fun ensureRoot(context: Context, log: (String) -> Unit = {}): File {
        val root = rootDir(context)
        val marker = File(root, "system/bin/mocomp")
        if (marker.isFile) return root
        val img = ensureImage(context, log)
        val tool = installTool(context, "imgfs-arm64")
        log("解 ext4 到盒子 …")
        val p = ProcessBuilder(tool.absolutePath, "extract", img.absolutePath, "/", root.absolutePath, "--all")
            .redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        if (p.waitFor() != 0) error("ext4 解包失败：${text.takeLast(120)}")
        log(text.trim().lines().lastOrNull() ?: "已解包")
        if (!marker.isFile) error("解包后没有 system/bin/mocomp")
        return root
    }

    /**
     * 渲染一帧。page 取 home / allapps / notify / settings；
     * taps 是「x,y」列表，用来模拟点击后再出图。
     */
    fun render(
        context: Context,
        page: String = "home",
        size: String = "1080x2400",
        taps: List<String> = emptyList(),
        imageOverride: File? = null,
        log: (String) -> Unit = {}
    ): Bitmap {
        val root = if (imageOverride != null) extractExternal(context, imageOverride, log) else ensureRoot(context, log)
        val out = File(baseDir(context), "frame_$page.ppm")
        out.delete()
        val bin = File(root, "system/bin/mocomp")
        val argv = mutableListOf(
            bin.absolutePath, "--root", root.absolutePath,
            "--out", out.absolutePath, "--size", size, "--page", page
        )
        taps.forEach { argv += listOf("--tap", it) }
        log("mocomp --page $page --size $size")
        val p = ProcessBuilder(argv)
            .directory(root)
            .redirectErrorStream(true)
            .start()
        val text = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        if (!out.isFile || out.length() == 0L) {
            error("mocomp 没出帧（rc=$code）${text.takeLast(160)}")
        }
        log("出帧 ${out.length() / 1024} KB")
        return decodePpm(out) ?: error("PPM 解码失败")
    }

    /** 用户导入的镜像：按魔数分流 ext4 / EROFS，解到 <base>/ext-<name>/ */
    fun extractExternal(context: Context, image: File, log: (String) -> Unit = {}): File {
        val tag = Integer.toHexString(image.absolutePath.hashCode())
        val root = File(baseDir(context), "ext-$tag")
        val marker = File(root, "system/bin/mocomp")
        if (marker.isFile) return root
        val real = resolvePartition(image)
        val erofs = isErofs(real)
        val tool = installTool(context, if (erofs) "erofs-arm64" else "imgfs-arm64")
        log("容器解包 ${real.name} · ${if (real != image) "（跳过 boot/内核文件）" else ""}")
        val argv = if (erofs)
            arrayOf(tool.absolutePath, "extract", real.absolutePath, root.absolutePath, "--keep-mode")
        else
            arrayOf(tool.absolutePath, "extract", real.absolutePath, "/", root.absolutePath, "--all")
        val p = ProcessBuilder(*argv).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        log(text.trim().lines().lastOrNull() ?: "")
        if (!marker.isFile) {
            installBundledMocomp(context, root, log)
        }
        if (!marker.isFile) error("镜像里没有客机用户态（system/bin/mocomp），容器跑不了这个包")
        return root
    }

    /** 镜像里没有 mocomp 时，补一份内置的客机合成器，让容器仍能出画面 */
    fun installBundledMocomp(context: Context, root: File, log: (String) -> Unit = {}) {
        runCatching {
            val dir = File(root, "system/bin").apply { mkdirs() }
            val dst = File(dir, "mocomp")
            context.assets.open("andbox/mocomp-arm64").use { ins ->
                FileOutputStream(dst).use { out -> ins.copyTo(out, 1 shl 16) }
            }
            dst.setExecutable(true, false)
            log("镜像里没有 mocomp，已补内置合成器（${dst.length() / 1024} KB）")
        }
    }

    /** 是不是可直接解的分区镜像（ext4 / EROFS / sparse） */
    fun isPartitionImage(f: File): Boolean = runCatching {
        if (!f.isFile || f.length() < 4096) return@runCatching false
        f.inputStream().use { ins ->
            val head = ByteArray(4096)
            val n = ins.read(head)
            if (n < 2048) return@runCatching false
            val ext4 = (head[1080].toInt() and 0xFF) == 0x53 && (head[1081].toInt() and 0xFF) == 0xEF
            val erofs = (head[1024].toInt() and 0xFF) == 0xE2 && (head[1025].toInt() and 0xFF) == 0xE1 &&
                    (head[1026].toInt() and 0xFF) == 0xF5 && (head[1027].toInt() and 0xFF) == 0xE0
            val sparse = (head[0].toInt() and 0xFF) == 0x3A && (head[1].toInt() and 0xFF) == 0xFF &&
                    (head[2].toInt() and 0xFF) == 0x26 && (head[3].toInt() and 0xFF) == 0xED
            ext4 || erofs || sparse
        }
    }.getOrDefault(false)

    /**
     * 容器只认分区镜像（system.img 这一类）。给的是 boot.img 或目录时，
     * 在同目录里挑一个真的分区镜像，优先名字带 system 的、其次最大那个。
     */
    fun resolvePartition(hint: File): File {
        if (isPartitionImage(hint)) return hint
        val dir = if (hint.isDirectory) hint else hint.parentFile
            ?: error("找不到镜像所在目录")
        val cands = dir.listFiles()?.filter { it.isFile && isPartitionImage(it) }.orEmpty()
        if (cands.isEmpty()) error("这个包里没有可解的分区镜像（只有 boot.img/内核这类文件时容器跑不了）")
        return cands.firstOrNull { it.name.contains("system", true) }
            ?: cands.maxByOrNull { it.length() }!!
    }

    fun isErofs(image: File): Boolean = runCatching {
        image.inputStream().use { ins ->
            val head = ByteArray(1028)
            if (ins.read(head) < 1028) return@use false
            val m = (head[1024].toInt() and 0xFF) or ((head[1025].toInt() and 0xFF) shl 8) or
                    ((head[1026].toInt() and 0xFF) shl 16) or ((head[1027].toInt() and 0xFF) shl 24)
            m == 0xE0F5E1E2.toInt()
        }
    }.getOrDefault(false)

    /** P6 二进制 PPM → Bitmap */
    private fun decodePpm(file: File): Bitmap? {
        val bytes = file.readBytes()
        if (bytes.size < 16 || bytes[0] != 'P'.code.toByte() || bytes[1] != '6'.code.toByte()) return null
        var i = 2
        val fields = ArrayList<Int>(3)
        while (fields.size < 3 && i < bytes.size) {
            while (i < bytes.size && bytes[i].toInt().toChar().isWhitespace()) i++
            if (i < bytes.size && bytes[i] == '#'.code.toByte()) {
                while (i < bytes.size && bytes[i] != '\n'.code.toByte()) i++
                continue
            }
            var v = 0
            while (i < bytes.size && bytes[i].toInt().toChar().isDigit()) {
                v = v * 10 + (bytes[i] - '0'.code.toByte())
                i++
            }
            fields += v
        }
        if (fields.size < 3) return null
        while (i < bytes.size && bytes[i].toInt().toChar().isWhitespace()) i++
        val w = fields[0]
        val h = fields[1]
        val need = w * h * 3
        if (w <= 0 || h <= 0 || bytes.size - i < need) return null
        val px = IntArray(w * h)
        var k = i
        for (n in 0 until w * h) {
            val r = bytes[k].toInt() and 0xFF
            val g = bytes[k + 1].toInt() and 0xFF
            val b = bytes[k + 2].toInt() and 0xFF
            k += 3
            px[n] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun installTool(context: Context, name: String): File {
        val dir = File(context.filesDir, "andbox/bin").apply { mkdirs() }
        val out = File(dir, name)
        if (!out.isFile || out.length() == 0L) {
            context.assets.open("andbox/$name").use { input ->
                out.outputStream().use { o -> input.copyTo(o) }
            }
        }
        out.setExecutable(true, false)
        return out
    }

    /** 保留一张 PNG 方便用户导出/分享 */
    fun savePng(context: Context, bmp: Bitmap, name: String): File {
        val f = File(baseDir(context), name)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return f
    }

    fun loadFromFile(path: String): Bitmap? = BitmapFactory.decodeFile(path)
}