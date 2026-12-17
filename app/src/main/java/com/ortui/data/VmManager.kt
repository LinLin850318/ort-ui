// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.Locale

/**
 * 虚拟机实例的落地管理：删除、重置数据、导出/导入、复制、保留数据重装、
 * 精简组件记录、内容导出/导入。全部直接操作 [root] 下的目录，不依赖 UI。
 *
 * 目录约定（每个虚拟机一个目录）：
 * ```
 * <root>/<id>/manifest.txt      键值清单（名称、来源 ROM、时间、镜像名）
 * <root>/<id>/images/           系统镜像（system、vendor、product、boot…）
 * <root>/<id>/userdata.img      用户数据（重置/重装时保留或清空的就是它）
 * <root>/<id>/slim.txt          已精简的组件
 * <root>/<id>/snapshots/        QEMU 快照状态文件
 * ```
 * 备份包是普通 zip：`manifest.txt` + `images/` + `userdata.img`（可选）+ `slim.txt`，
 * 所以能直接通过「导入 ROM」恢复，也能拷到别的设备。
 */
class VmManager(private val root: File) {

    data class Vm(
        val id: String,
        val dir: File,
        val manifest: Manifest
    ) {
        val name: String get() = manifest.name
        /** 新建实例用 `images/`；直接登记进来的镜像目录就没有子目录，落回自身。 */
        val imagesDir: File get() = File(dir, "images").takeIf { it.isDirectory } ?: dir
        val userData: File get() = File(dir, USERDATA)
        val slimFile: File get() = File(dir, "slim.txt")
        val snapshotsDir: File get() = File(dir, "snapshots")
    }

    data class Manifest(
        val id: String,
        val name: String,
        val rom: String = "",
        val arch: String = "arm64",
        val packageType: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = createdAt,
        val images: List<String> = emptyList()
    ) {
        fun encode(): String = buildString {
            appendLine("format=ortui-vm/1")
            appendLine("id=$id")
            appendLine("name=${escape(name)}")
            appendLine("rom=${escape(rom)}")
            appendLine("arch=$arch")
            appendLine("packageType=$packageType")
            appendLine("createdAt=$createdAt")
            appendLine("updatedAt=$updatedAt")
            images.forEach { appendLine("image=${escape(it)}") }
        }

        companion object {
            fun decode(text: String): Manifest? {
                val map = text.lineSequence()
                    .filter { it.contains('=') }
                    .map { it.substringBefore('=') to unescape(it.substringAfter('=')) }
                    .toList()
                val fields = map.toMap()
                if (fields["format"] != "ortui-vm/1") return null
                val id = fields["id"] ?: return null
                return Manifest(
                    id = id,
                    name = fields["name"] ?: id,
                    rom = fields["rom"] ?: "",
                    arch = fields["arch"] ?: "arm64",
                    packageType = fields["packageType"] ?: "",
                    createdAt = fields["createdAt"]?.toLongOrNull() ?: 0L,
                    updatedAt = fields["updatedAt"]?.toLongOrNull() ?: 0L,
                    images = map.filter { it.first == "image" }.map { it.second }
                )
            }

            private fun escape(value: String) = value
                .replace("\\", "\\\\")
                .replace("\n", "\\n")
                .replace("=", "\\e")

            private fun unescape(value: String): String {
                val out = StringBuilder(value.length)
                var i = 0
                while (i < value.length) {
                    val c = value[i]
                    if (c == '\\' && i + 1 < value.length) {
                        when (value[i + 1]) {
                            'n' -> out.append('\n')
                            'e' -> out.append('=')
                            '\\' -> out.append('\\')
                            else -> out.append(value[i + 1])
                        }
                        i += 2
                    } else {
                        out.append(c)
                        i++
                    }
                }
                return out.toString()
            }
        }
    }

    class VmException(message: String) : IOException(message)

    fun list(): List<Vm> = (root.listFiles() ?: emptyArray())
        .filter { it.isDirectory && File(it, MANIFEST).isFile }
        .mapNotNull { open(it) }
        .sortedByDescending { it.manifest.updatedAt }

    fun open(dir: File): Vm? {
        val manifest = runCatching {
            Manifest.decode(File(dir, MANIFEST).readText())
        }.getOrNull() ?: return null
        return Vm(manifest.id, dir, manifest)
    }

    fun byId(id: String): Vm? = open(File(root, id))

    // ---- 危险操作 ----

    /** 删除虚拟机：整个目录，包括用户数据与快照。 */
    fun delete(id: String): Boolean {
        val dir = File(root, id).canonicalFile
        if (dir.parentFile != root.canonicalFile) throw VmException("路径越界：$id")
        return dir.deleteRecursively()
    }

    /** 重置虚拟机数据：只删用户数据，系统镜像与配置保留。 */
    fun resetData(id: String) {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        if (!vm.userData.delete() && vm.userData.exists()) throw VmException("用户数据删除失败")
        vm.snapshotsDir.listFiles()?.forEach { it.delete() }
        touch(vm)
    }

    // ---- 导出 / 导入 ----

    /**
     * 导出为 ZIP 备份。[includeUserData] 为 true 时连用户数据一起打包，
     * 恢复后就是完整状态；关掉则只保留系统与配置（体积小，适合传给别人）。
     */
    fun export(id: String, target: File, includeUserData: Boolean = true, onProgress: ((String) -> Unit)? = null) {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".part")
        tmp.delete()
        try {
            ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(vm.manifest.encode().toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
                if (includeUserData && vm.userData.isFile) {
                    onProgress?.invoke("打包用户数据")
                    addFile(zip, vm.userData, USERDATA)
                }
                if (vm.slimFile.isFile) addFile(zip, vm.slimFile, "slim.txt")
                imageFiles(vm).forEach { image ->
                    onProgress?.invoke("打包 ${image.name}")
                    addFile(zip, image, "images/${image.name}")
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress?.invoke("已导出 ${target.name}")
        } catch (e: Exception) {
            tmp.delete()
            throw if (e is VmException) e else VmException("导出失败：${e.message}")
        }
    }

    /**
     * 导入备份。落点目录用新 id（[id] 或时间戳），不会覆盖已有虚拟机。
     * 拒绝 `../`、绝对路径等越界条目。
     */
    fun importBackup(zipFile: File, id: String? = null): Vm {
        val newId = id ?: "vm-" + System.currentTimeMillis().toString(36)
        val dir = File(root, newId).canonicalFile
        if (dir.parentFile != root.canonicalFile) throw VmException("非法 id：$newId")
        if (dir.exists()) throw VmException("已存在同名虚拟机：$newId")
        dir.mkdirs()
        var manifest: Manifest? = null
        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val name = entry.name.replace('\\', '/')
                    if (entry.isDirectory) {
                        entry = zip.nextEntry
                        continue
                    }
                    if (name.startsWith("/") || name.split('/').any { it == ".." }) {
                        throw VmException("备份包含越界路径：$name")
                    }
                    val target = when {
                        name == MANIFEST -> File(dir, MANIFEST)
                        name == "slim.txt" -> File(dir, "slim.txt")
                        name == USERDATA -> File(dir, USERDATA)
                        name.startsWith("images/") -> {
                            val base = File(name).name
                            File(dir, "images/$base").apply { parentFile?.mkdirs() }
                        }
                        else -> null
                    }
                    if (target != null) {
                        target.outputStream().use { zip.copyTo(it, 1 shl 20) }
                        if (name == MANIFEST) manifest = Manifest.decode(target.readText())
                    }
                    entry = zip.nextEntry
                }
            }
            val parsed = manifest ?: throw VmException("备份缺少 manifest.txt，不是 ORT-UI 虚拟机备份")
            val finalManifest = parsed.copy(id = newId, updatedAt = System.currentTimeMillis())
            File(dir, MANIFEST).writeText(finalManifest.encode())
            return Vm(newId, dir, finalManifest)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw if (e is VmException) e else VmException("导入失败：${e.message}")
        }
    }

    // ---- 复制 ----

    /**
     * 基于当前镜像新建虚拟机：复制配置、已刷补丁（slim.txt 记录的精简清单）
     * 与全部系统镜像，**不复制用户数据与快照**。
     */
    fun clone(id: String, newName: String? = null): Vm {
        val source = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val newId = "vm-" + System.currentTimeMillis().toString(36)
        val dir = File(root, newId)
        dir.mkdirs()
        try {
            imageFiles(source).forEach { image ->
                image.copyTo(File(dir, "images/${image.name}"), overwrite = true)
            }
            if (source.slimFile.isFile) source.slimFile.copyTo(File(dir, "slim.txt"), overwrite = true)
            val manifest = source.manifest.copy(
                id = newId,
                name = newName ?: (source.manifest.name + " 副本"),
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis()
            )
            File(dir, MANIFEST).writeText(manifest.encode())
            return Vm(newId, dir, manifest)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw if (e is VmException) e else VmException("复制失败：${e.message}")
        }
    }

    // ---- 保留数据重装 ----

    /**
     * 用新的 ROM 镜像替换系统分区，保留 userdata.img 与精简记录。
     * [newImages] 通常是解包目录里的 *.img。
     */
    fun reinstall(id: String, newImages: List<File>, romName: String? = null, onProgress: ((String) -> Unit)? = null): Vm {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        if (newImages.isEmpty()) throw VmException("没有可用的系统镜像")
        val staging = File(vm.dir, "images.new")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            newImages.forEach { image ->
                if (!image.isFile) return@forEach
                onProgress?.invoke("写入 ${image.name}")
                image.copyTo(File(staging, image.name), overwrite = true)
            }
            val produced = staging.listFiles()?.filter { it.isFile } ?: emptyList()
            if (produced.isEmpty()) throw VmException("镜像复制失败，未替换任何分区")
            val imagesDir = vm.imagesDir
            imagesDir.deleteRecursively()
            if (!staging.renameTo(imagesDir)) {
                imagesDir.mkdirs()
                produced.forEach { it.copyTo(File(imagesDir, it.name), overwrite = true) }
                staging.deleteRecursively()
            }
            val manifest = vm.manifest.copy(
                rom = romName ?: vm.manifest.rom,
                updatedAt = System.currentTimeMillis(),
                images = imageFiles(vm).map { it.name }
            )
            File(vm.dir, MANIFEST).writeText(manifest.encode())
            return Vm(vm.id, vm.dir, manifest)
        } catch (e: Exception) {
            staging.deleteRecursively()
            throw if (e is VmException) e else VmException("重装失败：${e.message}")
        }
    }

    // ---- 精简组件 ----

    /** 记录要精简的组件；实际移除在客机侧按这份清单执行。 */
    fun slim(id: String, components: List<String>): List<String> {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val clean = components.map { it.trim() }.filter { it.isNotEmpty() && ' ' !in it }.distinct().sorted()
        vm.slimFile.writeText(clean.joinToString("\n"))
        touch(vm)
        return clean
    }

    fun slimmed(id: String): List<String> =
        byId(id)?.slimFile?.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() } ?: emptyList()

    fun restoreComponents(id: String, components: List<String>): List<String> {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val left = slimmed(id).toMutableList()
        left.removeAll(components.toSet())
        vm.slimFile.writeText(left.joinToString("\n"))
        touch(vm)
        return left
    }

    // ---- 内容导入 / 导出 ----

    /** 从虚拟机复制文件到宿主目录；[relative] 是虚拟机内相对路径。 */
    fun exportContent(id: String, relative: String, destinationDir: File): List<File> {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val source = File(vm.dir, "content").resolve(relative).canonicalFile
        val base = File(vm.dir, "content").canonicalFile
        if (!source.path.startsWith(base.path)) throw VmException("路径越界：$relative")
        if (!source.exists()) throw VmException("虚拟机里没有这个文件：$relative")
        destinationDir.mkdirs()
        val produced = mutableListOf<File>()
        if (source.isDirectory) {
            source.walkTopDown().filter { it.isFile }.forEach { file ->
                val rel = file.relativeTo(source).path
                val out = File(destinationDir, rel)
                out.parentFile?.mkdirs()
                file.copyTo(out, overwrite = true)
                produced += out
            }
        } else {
            val out = File(destinationDir, source.name)
            source.copyTo(out, overwrite = true)
            produced += out
        }
        return produced
    }

    /** 把宿主文件放进虚拟机的 Download 目录（[makeDirs] 控制是否建子目录）。 */
    fun importContent(id: String, files: List<File>, makeDirs: Boolean = true): List<File> {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val download = File(vm.dir, "content/Download")
        if (makeDirs) download.mkdirs()
        val produced = mutableListOf<File>()
        files.forEach { file ->
            if (!file.isFile) return@forEach
            val out = File(download, file.name)
            file.copyTo(out, overwrite = true)
            produced += out
        }
        touch(vm)
        return produced
    }

    // ---- 概览 ----

    data class Overview(
        val id: String,
        val name: String,
        val rom: String,
        val createdAt: Long,
        val updatedAt: Long,
        val imageBytes: Long,
        val dataBytes: Long,
        val images: List<String>,
        val slimmed: List<String>,
        val snapshots: Int
    )

    fun overview(id: String): Overview {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val images = imageFiles(vm)
        return Overview(
            id = vm.id,
            name = vm.manifest.name,
            rom = vm.manifest.rom,
            createdAt = vm.manifest.createdAt,
            updatedAt = vm.manifest.updatedAt,
            imageBytes = images.sumOf { it.length() },
            dataBytes = if (vm.userData.isFile) vm.userData.length() else 0L,
            images = images.map { it.name }.sorted(),
            slimmed = slimmed(id),
            snapshots = vm.snapshotsDir.listFiles()?.count { it.isFile } ?: 0
        )
    }

    /** 镜像指纹，用于判断「这个包和现在装的是不是同一个」。 */
    fun fingerprint(id: String): String {
        val vm = byId(id) ?: throw VmException("虚拟机不存在：$id")
        val digest = MessageDigest.getInstance("SHA-256")
        imageFiles(vm).sortedBy { it.name }.forEach { image ->
            digest.update(image.name.toByteArray())
            image.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun touch(vm: Vm) {
        File(vm.dir, MANIFEST).writeText(vm.manifest.copy(updatedAt = System.currentTimeMillis()).encode())
    }

    private fun addFile(zip: ZipOutputStream, file: File, entryName: String) {
        zip.putNextEntry(ZipEntry(entryName))
        file.inputStream().use { it.copyTo(zip, 1 shl 20) }
        zip.closeEntry()
    }

    /** 镜像目录里混着日志、配置时只认这些扩展名，避免把整个目录打进备份。 */
    private fun imageFiles(vm: Vm): List<File> {
        val dir = vm.imagesDir
        val all = dir.listFiles()?.filter { it.isFile } ?: return emptyList()
        if (dir != vm.dir) return all
        return all.filter {
            it.extension.lowercase(Locale.US) in IMAGE_EXTENSIONS && it.name != USERDATA
        }
    }

    /**
     * 把已经导入的镜像目录登记成虚拟机（不搬文件）：写一份 manifest.txt，
     * 之后导出、复制、重置数据、精简都按同一套接口走。
     */
    fun adopt(imageDir: File, id: String, name: String, rom: String = "", arch: String = "arm64"): Vm {
        if (!imageDir.isDirectory) throw VmException("镜像目录不存在：${imageDir.absolutePath}")
        val existing = open(imageDir)
        if (existing != null && existing.manifest.name.isNotBlank()) return existing
        val manifest = Manifest(
            id = id,
            name = name,
            rom = rom,
            arch = arch,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )
        File(imageDir, MANIFEST).writeText(manifest.encode())
        return Vm(id, imageDir, manifest)
    }

    companion object {
        const val MANIFEST = "manifest.txt"
        private val IMAGE_EXTENSIONS = setOf("img", "raw", "qcow2", "bin", "iso", "qcow", "vhd", "vhdx", "vmdk", "vdi")
        const val USERDATA = "userdata.img"
    }
}