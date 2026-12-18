// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.vm

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 单台虚拟机的可调参数。全部是可持久化的纯数据，方便导出/复制/重装时原样带走。
 *
 * 语义对齐 AndVM 的分组：配置（build.prop、端口、共享目录、安全策略、显示、引擎、
 * 网络代理、设备映射）、精简内容、补丁列表。
 */
data class VmSettings(
    /** build.prop 覆盖：key -> value；value 为空表示「使用 ROM 默认值」。 */
    val buildProp: Map<String, String> = emptyMap(),
    /** 宿主机端口 -> 虚拟机端口。 */
    val portForwards: List<PortForward> = emptyList(),
    /** 共享文件夹开关；关闭时不生成 virtfs。 */
    val sharedFolder: Boolean = true,
    /** SELinux 运行模式：null 跟随 ROM，true=permissive，false=enforcing。 */
    val selinuxPermissive: Boolean? = null,
    /** 图形驱动：auto / virgl / swiftshader（客机侧值，宿主只记录）。 */
    val glesDriver: String = "auto",
    /** 状态栏 DPI，null 跟随 ROM。 */
    val densityDpi: Int? = null,
    /** 分辨率覆盖，如 "1280x720"；null 跟随 ROM。 */
    val resolution: String? = null,
    /** 引擎：HOST=共享宿主内核（快），INDEPENDENT=独立内核（可快照）。 */
    val engine: Engine = Engine.INDEPENDENT,
    /** HTTP 代理，空表示直连。 */
    val proxy: String? = null,
    /** 关闭后不出网。 */
    val networkEnabled: Boolean = true,
    /** 允许外部网络连接 ADB。 */
    val allowExternalAdb: Boolean = false,
    /** 无线 ADB。 */
    val wirelessAdb: Boolean = false,
    /** 设备映射：camera/mic/gps/wifi/bt/cellular/sensors/vibration/battery -> on/off。 */
    val deviceMap: Map<String, Boolean> = DEFAULT_DEVICE_MAP,
    /** 与宿主双向同步剪贴板文本。 */
    val clipboardSync: Boolean = true,
    /** 把虚拟机通知映射到宿主。 */
    val notificationMirror: Boolean = false,
    /** 精简掉的组件包名列表，可恢复。 */
    val trimmed: List<String> = emptyList()
) {
    enum class Engine { HOST, INDEPENDENT }

    data class PortForward(val host: Int, val guest: Int)

    fun toJson(): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("buildProp", JSONObject(buildProp))
        root.put("portForwards", JSONArray().apply {
            portForwards.forEach { put(JSONObject().put("host", it.host).put("guest", it.guest)) }
        })
        root.put("sharedFolder", sharedFolder)
        selinuxPermissive?.let { root.put("selinuxPermissive", it) }
        root.put("glesDriver", glesDriver)
        densityDpi?.let { root.put("densityDpi", it) }
        resolution?.let { root.put("resolution", it) }
        root.put("engine", engine.name)
        proxy?.let { root.put("proxy", it) }
        root.put("networkEnabled", networkEnabled)
        root.put("allowExternalAdb", allowExternalAdb)
        root.put("wirelessAdb", wirelessAdb)
        root.put("deviceMap", JSONObject(deviceMap))
        root.put("clipboardSync", clipboardSync)
        root.put("notificationMirror", notificationMirror)
        root.put("trimmed", JSONArray(trimmed))
        return root.toString(2)
    }

    /** build.prop 覆盖文本，一行一个 `key=value`；空值表示跟随 ROM。 */
    fun buildPropText(): String =
        buildProp.entries.joinToString("\n") { (k, v) -> if (v.isBlank()) "$k=" else "$k=$v" }

    /**
     * 合并后的 kernel append 片段。只放客机内核认识的开关：
     * SELinux 与 DPI 都是 androidboot.*，其余属性走 build.prop 覆盖。
     */
    fun appendFlags(): List<String> = buildList {
        selinuxPermissive?.let { add("androidboot.selinux=" + if (it) "permissive" else "enforcing") }
        densityDpi?.let { add("androidboot.lcd_density=$it") }
    }

    companion object {
        val DEFAULT_DEVICE_MAP: Map<String, Boolean> = linkedMapOf(
            "camera" to true,
            "mic" to true,
            "gps" to true,
            "wifi" to true,
            "bluetooth" to false,
            "cellular" to false,
            "sensors" to true,
            "vibration" to true,
            "battery" to true
        )

        const val FILE_NAME = "vm-settings.json"

        fun fileIn(imageDir: File): File = File(imageDir, FILE_NAME)

        fun load(imageDir: File): VmSettings {
            val file = fileIn(imageDir)
            if (!file.isFile) return VmSettings()
            return runCatching { parse(file.readText()) }.getOrElse { VmSettings() }
        }

        fun save(imageDir: File, settings: VmSettings) {
            imageDir.mkdirs()
            fileIn(imageDir).writeText(settings.toJson())
        }

        fun parse(text: String): VmSettings {
            val root = JSONObject(text)
            val prop = root.optJSONObject("buildProp")?.let { obj ->
                obj.keys().asSequence().associateWith { obj.optString(it) }
            } ?: emptyMap()
            val ports = root.optJSONArray("portForwards")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val host = o.optInt("host", 0)
                    val guest = o.optInt("guest", 0)
                    if (host in 1..65535 && guest in 1..65535) PortForward(host, guest) else null
                }
            } ?: emptyList()
            val devices = root.optJSONObject("deviceMap")?.let { obj ->
                DEFAULT_DEVICE_MAP.keys.associateWith { obj.optBoolean(it, DEFAULT_DEVICE_MAP[it] == true) }
            } ?: DEFAULT_DEVICE_MAP
            val trimmed = root.optJSONArray("trimmed")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            } ?: emptyList()
            return VmSettings(
                buildProp = prop,
                portForwards = ports,
                sharedFolder = root.optBoolean("sharedFolder", true),
                selinuxPermissive = if (root.has("selinuxPermissive")) root.optBoolean("selinuxPermissive") else null,
                glesDriver = root.optString("glesDriver", "auto"),
                densityDpi = root.optInt("densityDpi", 0).takeIf { it in 120..960 },
                resolution = root.optString("resolution").takeIf { it.matches(Regex("\\d{3,5}x\\d{3,5}")) },
                engine = runCatching { Engine.valueOf(root.optString("engine", "INDEPENDENT")) }
                    .getOrDefault(Engine.INDEPENDENT),
                proxy = root.optString("proxy").takeIf { it.isNotBlank() },
                networkEnabled = root.optBoolean("networkEnabled", true),
                allowExternalAdb = root.optBoolean("allowExternalAdb", false),
                wirelessAdb = root.optBoolean("wirelessAdb", false),
                deviceMap = devices,
                clipboardSync = root.optBoolean("clipboardSync", true),
                notificationMirror = root.optBoolean("notificationMirror", false),
                trimmed = trimmed
            )
        }

        /** 从 `key=value` 文本解析覆盖项；注释与空行忽略。 */
        fun parseBuildProp(text: String): Map<String, String> = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val at = line.indexOf('=')
                if (at <= 0) null else line.substring(0, at).trim() to line.substring(at + 1).trim()
            }
            .toMap()
    }
}