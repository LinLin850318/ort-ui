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

class RomRepository(private val context: Context) {

    private val root: File = File(context.filesDir, "library").apply { mkdirs() }
    private val indexFile = File(root, "index.json")
    private val prefs = context.getSharedPreferences("ort_store", Context.MODE_PRIVATE)

    private val _images = MutableStateFlow<List<SystemImage>>(emptyList())
    val images: StateFlow<List<SystemImage>> = _images.asStateFlow()

    private val _events = MutableStateFlow<List<String>>(emptyList())
    val events: StateFlow<List<String>> = _events.asStateFlow()

    init {
        reload()
        _events.value = readEvents()
    }

    fun libraryDir(): File = root

    @Synchronized
    fun reload() {
        val list = runCatching {
            val raw = if (indexFile.exists()) indexFile.readText() else "[]"
            val arr = JSONArray(raw)
            List(arr.length()) { SystemImage.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
        _images.value = list.sortedByDescending { it.importedAt }
    }

    @Synchronized
    fun upsert(image: SystemImage) {
        val list = _images.value.filterNot { it.id == image.id } + image
        persist(list)
        log("登记镜像 ${image.name}")
    }

    @Synchronized
    fun remove(image: SystemImage) {
        runCatching { File(image.dir).deleteRecursively() }
        val list = _images.value.filterNot { it.id == image.id }
        persist(list)
        log("删除镜像 ${image.name}")
    }

    fun byId(id: String?): SystemImage? = _images.value.firstOrNull { it.id == id }

    private fun persist(list: List<SystemImage>) {
        val arr = JSONArray()
        list.sortedByDescending { it.importedAt }.forEach { arr.put(it.toJson()) }
        runCatching {
            indexFile.parentFile?.mkdirs()
            indexFile.writeText(arr.toString())
        }
        _images.value = list.sortedByDescending { it.importedAt }
    }

    fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "$stamp  $message"
        val next = (listOf(line) + _events.value).take(40)
        _events.value = next
        runCatching { prefs.edit().putString("events", JSONArray(next).toString()).apply() }
    }

    private fun readEvents(): List<String> = runCatching {
        val raw = prefs.getString("events", null) ?: return emptyList()
        val arr = JSONArray(raw)
        List(arr.length()) { arr.optString(it) }
    }.getOrDefault(emptyList())
}
