// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.net.Uri
import com.ortui.model.BuiltinProfiles
import com.ortui.model.DeviceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

/**
 * 机型配置仓库。
 *
 * 优先级：用户导入文件（追加）> 远程 GitHub raw / Gitee raw > 本地 ETag 缓存 > APK 内置 assets 快照。
 * 单个文件失败不影响其它文件，未知字段与坏行由 [DeviceConfigParser] 跳过。
 */
class ConfigRepository(
    private val context: Context,
    private val scope: CoroutineScope
) {

    enum class Source(val label: String) {
        REMOTE("远程"),
        CACHE("本地缓存"),
        BUILTIN("内置快照")
    }

    data class State(
        val profiles: List<DeviceProfile> = emptyList(),
        val source: Source = Source.BUILTIN,
        val updatedAt: Long = 0L,
        val files: List<String> = emptyList(),
        val userEntries: Int = 0,
        val userFiles: Int = 0,
        val warnings: List<String> = emptyList(),
        val refreshing: Boolean = false,
        val notice: String = ""
    ) {
        val updatedLabel: String
            get() = if (updatedAt <= 0L) "尚未拉取"
            else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(updatedAt))
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val mutex = Mutex()
    private val cacheDir = File(context.filesDir, "config-cache")
    private val userDir = File(context.filesDir, "config-user")
    private val metaFile = File(cacheDir, "meta.properties")
    private val indexCache = File(cacheDir, "index.txt")

    private var baseProfiles: List<DeviceProfile> = emptyList()
    private var baseSource: Source = Source.BUILTIN
    private var baseUpdatedAt: Long = 0L
    private var baseFiles: List<String> = emptyList()

    fun init() {
        scope.launch {
            loadCachedOrBuiltin()
            refresh(force = false)
        }
    }

    fun refresh(force: Boolean) {
        scope.launch { refreshNow(force) }
    }

    fun importUserConfig(uri: Uri, overwrite: Boolean) {
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("无法读取所选文件")
                    val display = uri.lastPathSegment?.substringAfterLast('/') ?: "user.txt"
                    val safe = display.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]"), "_")
                        .ifBlank { "user" }
                    userDir.mkdirs()
                    if (overwrite) userDir.listFiles()?.forEach { it.delete() }
                    val target = File(userDir, "$safe-${System.currentTimeMillis()}.txt")
                    target.writeText(text)
                    val parsed = DeviceConfigParser.parse(text, target.name)
                    if (parsed.isEmpty()) {
                        target.delete()
                        error("文件里没有可识别的 [device] 段")
                    }
                    publish(
                        baseProfiles, baseSource, baseUpdatedAt, baseFiles,
                        notice = "已${if (overwrite) "覆盖" else "追加"}导入 ${parsed.size} 条机型配置"
                    )
                }.onFailure { error ->
                    _state.update { it.copy(notice = "导入配置失败：${error.message ?: error.javaClass.simpleName}") }
                }
            }
        }
    }

    private suspend fun loadCachedOrBuiltin() = withContext(Dispatchers.IO) {
        val cached = cacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt") && it.name != "index.txt" }
            .orEmpty()
        if (cached.isNotEmpty()) {
            baseFiles = cached.map { it.name }.sorted()
            baseProfiles = parseFiles(cached.map { it.name to it.readText() })
            baseSource = Source.CACHE
            baseUpdatedAt = cached.maxOfOrNull { it.lastModified() } ?: 0L
        } else {
            loadBuiltin()
        }
        publish(baseProfiles, baseSource, baseUpdatedAt, baseFiles)
    }

    private fun loadBuiltin() {
        baseFiles = builtinFiles()
        baseProfiles = parseFiles(baseFiles.map { name ->
            name to (context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() })
        })
        baseSource = Source.BUILTIN
        baseUpdatedAt = 0L
    }

    private fun builtinFiles(): List<String> =
        (context.assets.list("") ?: emptyArray())
            .filter { it.endsWith(".txt") && it != "README.txt" && it != "index.txt" }
            .sorted()

    private fun parseFiles(files: List<Pair<String, String>>): List<DeviceProfile> =
        files.flatMap { (name, text) ->
            runCatching { DeviceConfigParser.parse(text, name) }.getOrDefault(emptyList())
        }

    private suspend fun refreshNow(force: Boolean) = withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) return@withContext
        try {
            _state.update { it.copy(refreshing = true, notice = "") }
            val meta = loadMeta()
            val warnings = mutableListOf<String>()
            var remoteTouched = false
            var usedCache = false

            val index = fetchIndex(meta, force, warnings)
            val files = index.ifEmpty { baseFiles.ifEmpty { builtinFiles() } }

            val loaded = mutableListOf<Pair<String, String>>()
            files.forEach { name ->
                val cacheFile = File(cacheDir, name)
                val urlKey = "etag:$name"
                val etag = if (force) null else meta.getProperty(urlKey)
                val fetched = fetchRemote(REMOTE_PATH + name, GITEE_PATH + name, etag)
                when {
                    fetched == null -> {
                        if (cacheFile.isFile) {
                            usedCache = true
                            warnings += "$name：拉取失败，使用缓存"
                            loaded += name to cacheFile.readText()
                        } else {
                            warnings += "$name：拉取失败，使用内置快照"
                        }
                    }
                    fetched.notModified -> {
                        remoteTouched = true
                        if (cacheFile.isFile) {
                            loaded += name to cacheFile.readText()
                        }
                    }
                    else -> {
                        remoteTouched = true
                        cacheDir.mkdirs()
                        cacheFile.writeText(fetched.body)
                        fetched.etag?.let { meta.setProperty(urlKey, it) }
                        loaded += name to fetched.body
                    }
                }
            }

            val remoteProfiles = parseFiles(loaded)
            if (remoteProfiles.isNotEmpty()) {
                baseProfiles = remoteProfiles
                baseFiles = files
                baseSource = when {
                    remoteTouched -> Source.REMOTE
                    usedCache -> Source.CACHE
                    else -> Source.BUILTIN
                }
                baseUpdatedAt = if (baseSource == Source.REMOTE) System.currentTimeMillis()
                else cacheDir.listFiles()?.filter { it.name.endsWith(".txt") }
                    ?.maxOfOrNull { it.lastModified() } ?: 0L
            } else if (baseProfiles.isEmpty()) {
                loadBuiltin()
            }

            saveMeta(meta)
            publish(baseProfiles, baseSource, baseUpdatedAt, baseFiles, warnings)
        } finally {
            mutex.unlock()
            _state.update { it.copy(refreshing = false) }
        }
    }

    private fun publish(
        profiles: List<DeviceProfile>,
        source: Source,
        updatedAt: Long,
        files: List<String>,
        warnings: List<String> = _state.value.warnings,
        notice: String = _state.value.notice
    ) {
        val userFiles = userDir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt") }.orEmpty()
        val userProfiles = userFiles.flatMap { file ->
            runCatching { DeviceConfigParser.parse(file.readText(), file.name) }.getOrDefault(emptyList())
        }
        _state.update {
            it.copy(
                profiles = BuiltinProfiles.essential + profiles + userProfiles,
                source = source,
                updatedAt = updatedAt,
                files = files,
                userEntries = userProfiles.size,
                userFiles = userFiles.size,
                warnings = warnings,
                notice = notice
            )
        }
    }

    private suspend fun fetchIndex(
        meta: Properties,
        force: Boolean,
        warnings: MutableList<String>
    ): List<String> {
        val etag = if (force) null else meta.getProperty("etag:index.txt")
        val fetched = fetchRemote(REMOTE_PATH + "index.txt", GITEE_PATH + "index.txt", etag)
        if (fetched != null) {
            val body = if (fetched.notModified) {
                if (indexCache.isFile) indexCache.readText() else ""
            } else {
                cacheDir.mkdirs()
                indexCache.writeText(fetched.body)
                fetched.etag?.let { meta.setProperty("etag:index.txt", it) }
                fetched.body
            }
            val names = parseIndex(body)
            if (names.isNotEmpty()) return names
            warnings += "index.txt 为空或格式不正确，使用已缓存的文件列表"
        } else {
            warnings += "index.txt 拉取失败，使用已缓存的文件列表"
        }
        return if (indexCache.isFile) parseIndex(indexCache.readText()) else emptyList()
    }

    private fun parseIndex(text: String): List<String> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith(";") }
        .map { line ->
            val value = if (line.contains('=')) line.substringAfter('=').trim() else line
            value.substringAfterLast('/')
        }
        .filter { it.endsWith(".txt") && it != "index.txt" && !it.contains("..") && it.isNotEmpty() }
        .distinct()
        .toList()

    private data class Fetch(val body: String, val etag: String?, val notModified: Boolean = false)

    private fun fetchRemote(primary: String, fallback: String, etag: String?): Fetch? =
        httpGet(primary, etag) ?: httpGet(fallback, etag)

    private fun httpGet(url: String, etag: String?): Fetch? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                setRequestProperty("User-Agent", "ort-ui/1.1 (+Android)")
                if (!etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
                instanceFollowRedirects = true
            }
            when (val code = connection.responseCode) {
                304 -> Fetch("", etag, notModified = true)
                200 -> {
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    Fetch(body, connection.getHeaderField("ETag"))
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun loadMeta(): Properties = Properties().apply {
        runCatching { if (metaFile.isFile) metaFile.inputStream().use { load(it) } }
    }

    private fun saveMeta(meta: Properties) {
        runCatching {
            cacheDir.mkdirs()
            metaFile.outputStream().use { meta.store(it, "ort-ui config cache") }
        }
    }

    companion object {
        const val REMOTE_PATH = "https://raw.githubusercontent.com/LinLin850318/ort-ui-config/main/config/"
        const val GITEE_PATH = "https://gitee.com/Xie-2010/ort-ui-config/raw/main/config/"
    }
}
