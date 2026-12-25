// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.host

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 宿主桥：把手机的设备能力直接开给客机里的 PC 系统。
 *
 * 客机里的 Linux 与 App 共用同一网络栈，所以访问 `http://127.0.0.1:<port>/v1/...` 就是
 * 访问这台手机；不需要装驱动、不需要共享文件夹、也不需要 root。
 *
 * 每条请求都要带 token（`?token=` 或 `X-YouGuest-Token` 头），因为同一台手机上别的应用
 * 也能连 127.0.0.1；token 每次启动重新生成，显示在应用的"宿主"页。
 */
class HostBridge(private val context: Context) {

    data class Status(
        val running: Boolean = false,
        val port: Int = 0,
        val token: String = "",
        val requests: Int = 0,
        val lastPath: String = ""
    ) {
        /** 客机里应该访问的地址。 */
        // PRoot 与宿主共用同一网络命名空间，客机里 127.0.0.1 就是本机，不需要网关地址。
        val guestUrl: String get() = if (running) "http://127.0.0.1:$port" else ""
        val hostUrl: String get() = if (running) "http://127.0.0.1:$port" else ""
    }

    @Volatile
    var status: Status = Status()
        private set

    /** 桥起来（有了新 token / 端口）后通知外面，用来刷新客机里的 /etc/youguest.env。 */
    @Volatile
    var onStarted: ((Status) -> Unit)? = null

    @Volatile
    private var startedAt: Long = 0
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "host-bridge").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    /**
     * 设备映射：`real` 用这台手机的真实数据，`virtual` 换成一套固定的假数据。
     *
     * AndVM 的九项映射在 PC 语境下同样有用：客机里跑装机、跑测试，希望电量和定位是
     * 可重复的，不要每次开机都变；做演示时又希望看到真实电量。一个开关覆盖所有接口，
     * 客机拿到的 JSON 结构完全一致，只是数值来源不同。
     */
    @Volatile
    var virtualDevices: Boolean = false

    /** 传感器最新读数：客机每次来读都拿最近一次，不重放历史。 */
    private val sensorValues = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()
    private var sensors: SensorManager? = null
    private var sensorListener: SensorEventListener? = null

    val root: File = File(context.filesDir, "bridge").apply {
        mkdirs()
        File(this, "inbox").mkdirs()
        File(this, "outbox").mkdirs()
    }

    fun start(preferredPort: Int = 0): Status {
        stop()
        val token = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val socket = try {
            ServerSocket(preferredPort, 8, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            // 端口被占：退回随机端口，地址照样在状态里给出。
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        }
        socket.soTimeout = 0
        server = socket
        startedAt = System.currentTimeMillis()
        status = Status(running = true, port = socket.localPort, token = token)
        startSensors()
        acceptThread = Thread({
            while (socket.isClosed.not()) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                pool.execute { runCatching { serve(client) } }
            }
        }, "host-bridge-accept").apply { isDaemon = true; start() }
        runCatching { onStarted?.invoke(status) }
        return status
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        acceptThread = null
        stopSensors()
        status = status.copy(running = false)
    }

    // ---------------------------------------------------------------- HTTP

    private fun serve(socket: Socket) {
        socket.use { s ->
        s.soTimeout = 30_000
        val input = BufferedInputStream(s.getInputStream())
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        if (lines.isEmpty()) return
        val (method, target) = parseRequestLine(lines[0]) ?: return
        val headers = lines.drop(1).mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null else line.substring(0, i).trim().lowercase(Locale.US) to line.substring(i + 1).trim()
        }.toMap()
        val path = target.substringBefore('?')
        val query = parseQuery(target.substringAfter('?', ""))
        val bodyLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (bodyLength > 0) readN(input, bodyLength) else ByteArray(0)

        status = status.copy(requests = status.requests + 1, lastPath = "$method $path")

        if (path == "/" || path == "/index.json") {
            respond(s, 200, index())
            return
        }
        val supplied = query["token"] ?: headers["x-youguest-token"]
        if (supplied != status.token) {
            respond(s, 403, err("token 不对：在应用的「宿主」页复制完整地址"))
            return
        }

        val result = runCatching {
            when {
                // 客机里的 yg ping 打这个：只要它能回 JSON，就说明"客机 → 桥"这条链路是通的。
                path == "/v1/health" && method == "GET" -> JSONObject()
                    .put("ok", true)
                    .put("app", "YouGuest")
                    .put("version", com.ortui.BuildConfig.VERSION_NAME)
                    .put("versionCode", com.ortui.BuildConfig.VERSION_CODE)
                    .put("port", status.port)
                    .put("uptime", (System.currentTimeMillis() - startedAt) / 1000)
                path == "/v1/host" && method == "GET" -> hostInfo()
                path == "/v1/battery" && method == "GET" -> battery()
                path == "/v1/network" && method == "GET" -> network()
                path == "/v1/sensors" && method == "GET" -> sensors()
                path == "/v1/location" && method == "GET" -> location()
                path == "/v1/permissions" && method == "GET" -> permissions()
                path == "/v1/mapping" && method == "GET" ->
                    JSONObject().put("mode", if (virtualDevices) "virtual" else "real")
                path == "/v1/mapping" && method == "POST" -> {
                    val want = (if (body.isNotEmpty()) String(body, Charsets.UTF_8) else query["mode"].orEmpty()).trim()
                    val virtual = want.contains("virtual", true) || want == "1" || want.contains("虚拟")
                    virtualDevices = virtual
                    JSONObject().put("mode", if (virtual) "virtual" else "real")
                }
                path == "/v1/clipboard" && method == "GET" -> JSONObject().put("text", clipboardGet())
                path == "/v1/clipboard" && method == "POST" -> {
                    val text = if (body.isNotEmpty()) String(body, Charsets.UTF_8) else query["text"].orEmpty()
                    clipboardSet(text)
                    JSONObject().put("ok", true).put("length", text.length)
                }
                path == "/v1/notify" && method == "POST" -> notify(body)
                path == "/v1/apps" && method == "GET" -> apps()
                path == "/v1/wifi" && method == "GET" -> wifi()
                path == "/v1/volume" && method == "GET" -> JSONObject().put("music", volume())
                path == "/v1/volume" && method == "POST" -> {
                    val raw = if (body.isNotEmpty()) String(body, Charsets.UTF_8) else query["level"].orEmpty()
                    val level = raw.trim().trim('"').filter { it.isDigit() }.toIntOrNull()
                        ?: throw IllegalArgumentException("level 要是 0-100 的整数")
                    JSONObject().put("ok", true).put("music", setVolume(level))
                }
                path == "/v1/open" && (method == "GET" || method == "POST") -> open(
                    (if (body.isNotEmpty()) String(body, Charsets.UTF_8) else query["url"].orEmpty()).trim()
                )
                path == "/v1/toast" && method == "POST" ->
                    toast(if (body.isNotEmpty()) String(body, Charsets.UTF_8) else query["text"].orEmpty())
                path == "/v1/vibrate" && method == "POST" -> {
                    val raw = if (body.isNotEmpty()) String(body, Charsets.UTF_8) else query["ms"].orEmpty()
                    vibrate(raw.trim().trim('"').filter { it.isDigit() }.toIntOrNull() ?: 120)
                }
                path == "/v1/files" && method == "GET" -> listFiles(query["path"])
                path == "/v1/file" && method == "GET" -> return@runCatching download(s, query)
                path == "/v1/file" && (method == "PUT" || method == "POST") ->
                    upload(query, headers, body)
                else -> throw NoSuchElementException("没有这个接口：$method $path")
            }
        }
        result.onSuccess { json ->
            // 下载接口自己写完整个 body 了，不能回第二遍。
            if (!json.optBoolean("streamed")) respond(s, 200, json)
        }.onFailure { e ->
            val code = if (e is NoSuchElementException) 404 else 500
            runCatching { respond(s, code, err(e.message ?: e.javaClass.simpleName)) }
        }
        }
    }

    private fun index(): JSONObject = JSONObject().apply {
        put("app", "YouGuest")
        put("bridge", "v1")
        put("note", "客机与 App 同一网络栈：客机里直接 curl 127.0.0.1:<port>，请求带 ?token=")
        put("token_hint", "在应用「宿主」页复制带 token 的完整地址")
        put("endpoints", JSONArray(listOf(
            "GET  /v1/host", "GET  /v1/battery", "GET  /v1/network", "GET  /v1/sensors",
            "GET  /v1/location", "GET  /v1/permissions",
            "GET|POST /v1/mapping  (real|virtual)",
            "GET|POST /v1/clipboard", "POST /v1/notify",
            "GET  /v1/files?path=inbox", "GET  /v1/file?path=inbox/a.txt",
            "PUT  /v1/file?path=inbox/a.txt",
            "GET  /v1/apps", "GET  /v1/wifi", "GET|POST /v1/volume",
            "GET|POST /v1/open?url=", "POST /v1/toast", "POST /v1/vibrate"
        )))
        put("share", "共享目录 files/share 已绑到客机 /mnt/share")
        put("cli", "客机里装了 yg 命令：yg battery / yg clip 文本 / yg notify 标题 内容")
    }

    private fun hostInfo(): JSONObject = JSONObject().apply {
        put("manufacturer", Build.MANUFACTURER)
        put("brand", Build.BRAND)
        put("model", Build.MODEL)
        put("device", Build.DEVICE)
        put("android", Build.VERSION.RELEASE)
        put("sdk", Build.VERSION.SDK_INT)
        put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        put("cores", Runtime.getRuntime().availableProcessors())
        put("arch", System.getProperty("os.arch") ?: "")
        put("locale", Locale.getDefault().toString())
        put("uptime_s", SystemClock.elapsedRealtime() / 1000)
        put("screen", JSONObject().put("width", context.resources.displayMetrics.widthPixels)
            .put("height", context.resources.displayMetrics.heightPixels)
            .put("density", context.resources.displayMetrics.densityDpi))
        put("ram", memoryJson())
        put("storage", storageJson(context.filesDir.parentFile ?: context.filesDir))
        put("name", if (virtualDevices) "YouGuest Virtual Phone" else "${Build.MANUFACTURER} ${Build.MODEL}".trim())
    }

    private fun memoryJson(): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        return JSONObject().apply {
            put("total_mb", info.totalMem / 1024 / 1024)
            put("available_mb", info.availMem / 1024 / 1024)
            put("low", info.lowMemory)
        }
    }

    private fun storageJson(dir: File): JSONObject = runCatching {
        val stat = StatFs(dir.absolutePath)
        JSONObject()
            .put("total_mb", stat.totalBytes / 1024 / 1024)
            .put("free_mb", stat.availableBytes / 1024 / 1024)
    }.getOrDefault(JSONObject())

    private fun battery(): JSONObject {
        if (virtualDevices) return JSONObject()
            .put("level", 77).put("charging", true).put("temperature_c", 31.5)
            .put("voltage_mv", 4200).put("health", "good").put("source", "virtual")
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.isCharging ?: false
        val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.div(10.0) ?: 0.0
        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val health = when (intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            else -> "unknown"
        }
        return JSONObject()
            .put("level", level)
            .put("charging", charging)
            .put("temperature_c", temp)
            .put("voltage_mv", voltage)
            .put("health", health)
    }

    private fun network(): JSONObject {
        if (virtualDevices) return JSONObject()
            .put("wifi", true).put("cellular", false).put("ethernet", false)
            .put("vpn", false).put("metered", false).put("ip", "10.0.2.15").put("source", "virtual")
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val wifi = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
        return JSONObject().apply {
            put("connected", caps != null)
            put("wifi", caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false)
            put("cellular", caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ?: false)
            put("ethernet", caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ?: false)
            put("vpn", caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ?: false)
            put("metered", caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) } ?: false)
            runCatching { wifi?.connectionInfo?.ipAddress?.let { ip ->
                val v = ip.toLong() and 0xFFFFFFFFL
                put("ip", "%d.%d.%d.%d".format(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, (v shr 24) and 0xFF))
            } }
            put("hint", "客机与 App 共用网络栈，本机就是 127.0.0.1")
        }
    }

    private fun sensors(): JSONObject = if (virtualDevices) {
        JSONObject()
            .put("accelerometer", JSONObject().put("x", 0.0).put("y", 0.0).put("z", 9.81))
            .put("gyroscope", JSONObject().put("x", 0.0).put("y", 0.0).put("z", 0.0))
            .put("magnetometer", JSONObject().put("x", 0.0).put("y", 0.0).put("z", 48.0))
            .put("light", 320.0)
            .put("proximity", 5.0)
            .put("step_counter", 0.0)
            .put("pressure", 1013.25)
            .put("gravity", JSONObject().put("x", 0.0).put("y", 0.0).put("z", 9.81))
            .put("source", "virtual")
    } else JSONObject().apply {
        put("note", "只有注册过的传感器才有读数；没授权也不需要授权")
        sensorValues.forEach { (name, values) ->
            put(name, JSONArray(values.map { (Math.round(it * 1000f) / 1000f).toDouble() }))
        }
    }

    private fun location(): JSONObject {
        if (virtualDevices) return JSONObject()
            .put("provider", "virtual").put("latitude", 39.908722).put("longitude", 116.397499)
            .put("accuracy_m", 5.0).put("time_ms", System.currentTimeMillis()).put("source", "virtual")
        val granted = granted("android.permission.ACCESS_FINE_LOCATION") ||
            granted("android.permission.ACCESS_COARSE_LOCATION")
        if (!granted) {
            return JSONObject().put("available", false).put("reason", "未授予定位权限：到「宿主」页点授权")
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val loc = runCatching { lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            ?: runCatching { lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            ?: return JSONObject().put("available", false).put("reason", "还没有定位结果，先打开地图类应用定位一次")
        return JSONObject()
            .put("available", true)
            .put("lat", loc.latitude)
            .put("lon", loc.longitude)
            .put("accuracy_m", loc.accuracy.toDouble())
            .put("provider", loc.provider)
            .put("age_s", (System.currentTimeMillis() - loc.time) / 1000)
    }

    private fun permissions(): JSONObject {
        val list = listOf(
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA"
        )
        return JSONObject().apply {
            put("granted", JSONArray(list.filter { granted(it) }))
            put("missing", JSONArray(list.filterNot { granted(it) }))
            put("hint", "缺的权限在应用「宿主」页一键申请；文件与剪贴板不需要额外权限")
        }
    }

    private fun clipboardGet(): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return readClipboard()
        var text = ""
        val latch = CountDownLatch(1)
        main.post { text = readClipboard(); latch.countDown() }
        latch.await(2, TimeUnit.SECONDS)
        return text
    }

    private fun readClipboard(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
    }

    /** 客机里的复制动作 → 手机剪贴板（桌面页的 ServerCutText 走这里）。 */
    fun pushClipboard(text: String) = clipboardSet(text)

    fun clipboardText(): String = clipboardGet()

    private fun clipboardSet(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) cm.setPrimaryClip(ClipData.newPlainText("YouGuest", text))
        else main.post { cm.setPrimaryClip(ClipData.newPlainText("YouGuest", text)) }
    }

    private fun notify(body: ByteArray): JSONObject {
        val json = if (body.isEmpty()) JSONObject() else JSONObject(String(body, Charsets.UTF_8))
        val title = json.optString("title", "来自客机").ifBlank { "来自客机" }
        val text = json.optString("text", json.optString("body", ""))
        if (!granted("android.permission.POST_NOTIFICATIONS") && Build.VERSION.SDK_INT >= 33) {
            return JSONObject().put("ok", false).put("reason", "通知权限未授予：到「宿主」页授权")
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return JSONObject().put("ok", false).put("reason", "没有通知服务")
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("youguest", "YouGuest 客机", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val n = NotificationCompat.Builder(context, "youguest")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        return JSONObject().put("ok", true)
    }

    // ------------------------------------------------------- 直接接管手机

    /** 已安装的桌面应用（有 launcher 图标的），客机里可以据此做跳转或统计。 */
    private fun apps(): JSONObject {
        if (virtualDevices) {
            return JSONObject()
                .put("apps", JSONArray().put(JSONObject().put("label", "示例应用").put("package", "com.example.app")))
                .put("source", "virtual")
        }
        val pm = context.packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val arr = JSONArray()
        resolved.map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first }
            .forEach { (label, pkg) -> arr.put(JSONObject().put("label", label).put("package", pkg)) }
        return JSONObject().put("count", arr.length()).put("apps", arr)
    }

    /** Wi-Fi 名字与链路速率；读 SSID 需要定位权限，没有就明说。 */
    private fun wifi(): JSONObject {
        if (virtualDevices) return JSONObject().put("ssid", "YouGuest-Virtual").put("source", "virtual")
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return JSONObject().put("available", false).put("reason", "没有 Wi-Fi 服务")
        val info = runCatching { wm.connectionInfo }.getOrNull()
            ?: return JSONObject().put("available", false).put("reason", "读不到连接信息")
        val ssid = info.ssid?.trim('"').orEmpty()
        val needsLocation = ssid.isBlank() || ssid == "<unknown ssid>"
        return JSONObject()
            .put("available", !needsLocation)
            .put("ssid", if (needsLocation) "" else ssid)
            .put("bssid", info.bssid.orEmpty())
            .put("rssi", info.rssi)
            .put("link_mbps", info.linkSpeed)
            .put("freq_mhz", info.frequency)
            .apply { if (needsLocation) put("reason", "SSID 需要定位权限；到「宿主」页授权后重试") }
    }

    private fun volume(): Int {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return -1
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) * 100 / max
    }

    private fun setVolume(percent: Int): Int {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return -1
        val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (percent.coerceIn(0, 100) * max / 100)
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
        return target * 100 / max
    }

    /** 在手机上打开一个网址：客机里点链接，直接交给手机的浏览器。 */
    private fun open(url: String): JSONObject {
        if (url.isBlank()) throw IllegalArgumentException("缺少 url")
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return JSONObject().put("ok", true).put("opened", url)
    }

    private fun toast(text: String): JSONObject {
        val message = text.ifBlank { "来自客机" }
        main.post {
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
        }
        return JSONObject().put("ok", true)
    }

    private fun vibrate(ms: Int): JSONObject {
        val duration = ms.coerceIn(20, 2000).toLong()
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val vm = context.getSystemService(android.os.VibratorManager::class.java)
                vm?.defaultVibrator?.vibrate(android.os.VibrationEffect.createOneShot(duration, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
                @Suppress("DEPRECATION")
                v?.vibrate(duration)
            }
            true
        }.getOrDefault(false)
        return JSONObject().put("ok", ok).put("ms", duration)
    }

    private fun listFiles(path: String?): JSONObject {
        val dir = resolve(path ?: "inbox")
        if (!dir.isDirectory) throw NoSuchElementException("不是目录：${path ?: "inbox"}")
        val arr = JSONArray()
        dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
            arr.put(JSONObject().put("name", f.name).put("dir", f.isDirectory).put("size", f.length())
                .put("mtime", f.lastModified()))
        }
        return JSONObject().put("path", relative(dir)).put("entries", arr)
    }

    private fun download(socket: Socket, query: Map<String, String>): JSONObject {
        val file = resolve(query["path"] ?: throw NoSuchElementException("缺少 path"))
        if (!file.isFile) throw NoSuchElementException("没有这个文件：${query["path"]}")
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write("HTTP/1.1 200 OK\r\n".toByteArray())
        out.write("Content-Type: application/octet-stream\r\n".toByteArray())
        out.write("Content-Length: ${file.length()}\r\n".toByteArray())
        out.write("Content-Disposition: attachment; filename=\"${file.name}\"\r\n".toByteArray())
        out.write("Connection: close\r\n\r\n".toByteArray())
        file.inputStream().use { it.copyTo(out, 64 * 1024) }
        out.flush()
        // 已经自己回过包了，返回空对象让上层不再写第二遍。
        return JSONObject().put("streamed", true)
    }

    private fun upload(query: Map<String, String>, headers: Map<String, String>, body: ByteArray): JSONObject {
        val rel = query["path"] ?: throw NoSuchElementException("缺少 path，例如 inbox/a.txt")
        val file = resolve(rel)
        file.parentFile?.mkdirs()
        file.writeBytes(body)
        return JSONObject().put("ok", true).put("path", relative(file)).put("bytes", body.size)
    }

    private fun resolve(rel: String): File {
        val cleaned = rel.trimStart('/').replace("..", "")
        val target = File(root, cleaned)
        val canonical = target.canonicalFile
        if (!canonical.path.startsWith(root.canonicalFile.path)) {
            throw NoSuchElementException("路径越界：$rel")
        }
        return canonical
    }

    private fun relative(file: File): String = file.relativeTo(root).path.replace('\\', '/').ifBlank { "." }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- 传感器

    private fun startSensors() {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        sensors = sm
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val name = when (event.sensor.type) {
                    Sensor.TYPE_ACCELEROMETER -> "accelerometer"
                    Sensor.TYPE_GYROSCOPE -> "gyroscope"
                    Sensor.TYPE_MAGNETIC_FIELD -> "magnetometer"
                    Sensor.TYPE_LIGHT -> "light"
                    Sensor.TYPE_PROXIMITY -> "proximity"
                    Sensor.TYPE_STEP_COUNTER -> "step_counter"
                    Sensor.TYPE_PRESSURE -> "pressure"
                    Sensor.TYPE_GRAVITY -> "gravity"
                    else -> return
                }
                sensorValues[name] = event.values.copyOf()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sensorListener = listener
        listOf(
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY, Sensor.TYPE_STEP_COUNTER,
            Sensor.TYPE_PRESSURE, Sensor.TYPE_GRAVITY
        ).forEach { type ->
            sm.getDefaultSensor(type)?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
        }
    }

    private fun stopSensors() {
        sensors?.let { sm -> sensorListener?.let { sm.unregisterListener(it) } }
        sensorValues.clear()
        sensors = null
    }

    // ---------------------------------------------------------------- HTTP 细节

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 16384) {
            val c = input.read()
            if (c < 0) break
            sb.append(c.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.toString().dropLast(4)
        }
        return null
    }

    private fun parseRequestLine(line: String): Pair<String, String>? {
        val parts = line.split(' ')
        if (parts.size < 2) return null
        return parts[0].uppercase(Locale.US) to parts[1]
    }

    private fun parseQuery(raw: String): Map<String, String> =
        raw.split('&').filter { it.contains('=') }.associate { part ->
            val k = URLDecoder.decode(part.substringBefore('='), "UTF-8")
            val v = URLDecoder.decode(part.substringAfter('='), "UTF-8")
            k to v
        }

    private fun readN(input: InputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n <= 0) break
            read += n
        }
        return if (read == length) data else data.copyOf(read)
    }

    private fun respond(socket: Socket, code: Int, json: JSONObject) {
        if (json.optBoolean("streamed")) return
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val out: OutputStream = BufferedOutputStream(socket.getOutputStream())
        val reason = when (code) {
            200 -> "OK"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        out.write("HTTP/1.1 $code $reason\r\n".toByteArray())
        out.write("Content-Type: application/json; charset=utf-8\r\n".toByteArray())
        out.write("Content-Length: ${bytes.size}\r\n".toByteArray())
        out.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
        out.write("Connection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }

    private fun err(message: String) = JSONObject().put("ok", false).put("error", message)

    companion object {
        const val PORT = 7801

        /** 客机里复制粘贴即可用的一条命令。 */
        fun curlExample(url: String): String =
            "curl \"$url/v1/host\"    # 设备信息\n" +
                "curl \"$url/v1/battery\" # 电池\n" +
                "curl -X POST \"$url/v1/clipboard\" --data-binary \"hello\"\n" +
                "curl -T file.iso \"$url/v1/file?path=inbox/file.iso\""
    }
}
