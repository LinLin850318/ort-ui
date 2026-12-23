// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import com.ortui.model.SystemImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PC 镜像库：一台虚拟机 = 一个目录（ISO/磁盘 + 覆盖层）+ 索引 JSON 里的一行。
 * 只做存取，不碰 QEMU；启动配置在 [com.ortui.pc.PcRunner] 里生成。
 */
class ImageRepository(private val context: Context) {

    private val root: File = File(context.filesDir, "library").apply { mkdirs() }
    private val indexFile = File(root, "index.json")

    private val _images = MutableStateFlow<List<SystemImage>>(emptyList())
    val images: StateFlow<List<SystemImage>> = _images.asStateFlow()

    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events.asStateFlow()

    init {
        reload()
        _events.value = readEvents()
    }

    fun libraryDir(): File = root

    /** 新建一台虚拟机的落盘目录。 */
    fun newDir(name: String): File {
        val stamp = SimpleDateFormat("MMdd-HHmm", Locale.US).format(Date())
        val safe = name.replace(Regex("[^A-Za-z0-9\\u4e00-\\u9fa5._-]"), "_").take(24).ifBlank { "pc" }
        return File(root, "$safe-$stamp-${(1000..9999).random()}").apply { mkdirs() }
    }

    @Synchronized
    fun reload() {
        val list = runCatching {
            val raw = if (indexFile.exists()) indexFile.readText() else "[]"
            val arr = JSONArray(raw)
            List(arr.length()) { SystemImage.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
        _images.value = list.sortedByDescending { maxOf(it.importedAt, it.lastBootAt) }
    }

    @Synchronized
    fun upsert(image: SystemImage) {
        val list = _images.value.filterNot { it.id == image.id } + image
        persist(list)
        log("登记 ${image.name}")
    }

    @Synchronized
    fun remove(image: SystemImage) {
        // 只删库里自己的目录：直接引用用户原文件的那一条，删记录不删文件。
        val dir = File(image.dir).canonicalFile
        if (dir.path.startsWith(root.canonicalFile.path)) {
            runCatching { dir.deleteRecursively() }
        }
        val list = _images.value.filterNot { it.id == image.id }
        persist(list)
        log("删除 ${image.name}")
    }

    @Synchronized
    fun markBooted(id: String) {
        val image = byId(id) ?: return
        upsert(image.copy(lastBootAt = System.currentTimeMillis(), bootCount = image.bootCount + 1))
    }

    fun byId(id: String?): SystemImage? = _images.value.firstOrNull { it.id == id }

    private fun persist(list: List<SystemImage>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        runCatching { indexFile.writeText(arr.toString(2)) }
        _images.value = list.sortedByDescending { maxOf(it.importedAt, it.lastBootAt) }
    }

    private fun log(line: String) {
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        val kept = (_events.value + "$stamp  $line").takeLast(200)
        _events.value = kept
        runCatching { File(root, "events.log").appendText("$stamp  $line\n") }
    }

    private fun readEvents(): List<String> =
        runCatching { File(root, "events.log").readLines().takeLast(200) }.getOrDefault(emptyList())
}
