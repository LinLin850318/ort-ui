// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.hal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * 客机 HAL 的宿主端实现：音频出/入、传感器、相机，全部跑在 QEMU 已有的
 * virtio-serial 通道上。客机侧只需要按 `/dev/virtio-ports/ortui-hal-*` 读写
 * [HalProtocol] 帧，不需要新设备模型，也不需要重编 QEMU。
 *
 * 设计约束：
 * - 每个通道一条 unix socket，QEMU 作为客户端连上来（`-chardev socket,path=…`）。
 * - 客机没连时不做任何采集，避免占着麦克风和摄像头。
 * - 任何一路失败只影响该路，状态通过 [onStatus] 报给界面。
 */
class HalBridge(
    private val context: Context,
    private val dir: File,
    /** 设备权限策略：DENY 的口不建、MOCK 的口只喂假数据。 */
    private val policy: DevicePolicy = DevicePolicy(),
    private val onStatus: (String) -> Unit = {}
) {

    private val running = AtomicBoolean(false)
    private val threads = mutableListOf<Thread>()
    private val channels = mutableMapOf<Int, Channel>()
    private val statusLines = linkedMapOf<String, String>()

    private var camera: CameraSource? = null
    private var sensors: SensorSource? = null
    private var mockSensors: Thread? = null
    private var speaker: AudioTrack? = null
    private var microphone: AudioRecord? = null

    /** 建 socket 的路径，供 QemuConfig 生成 `-chardev socket,path=…`。 */
    fun socketPath(channel: Int): File = File(dir, "${HalProtocol.channelName(channel)}.sock")

    fun start() {
        if (!running.compareAndSet(false, true)) return
        dir.mkdirs()
        // 控制口永远开；其余按策略裁剪，DENY 的通道连 socket 都不建，
        // 客机在 /dev/virtio-ports 里根本看不到这个口。
        (listOf(HalProtocol.CH_CONTROL) + policy.openChannels()).distinct()
            .forEach { channel -> startChannel(channel) }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        channels.values.forEach { runCatching { it.close() } }
        channels.clear()
        threads.forEach { it.interrupt() }
        threads.clear()
        runCatching { speaker?.stop(); speaker?.release() }
        speaker = null
        runCatching { microphone?.stop(); microphone?.release() }
        microphone = null
        camera?.close(); camera = null
        sensors?.close(); sensors = null
        report("已停止")
    }

    fun status(): Map<String, String> = synchronized(statusLines) { statusLines.toMap() }

    // ---- 通道 ----

    private inner class Channel(val id: Int) {
        private val socketFile = socketPath(id)
        @Volatile private var server: LocalServerSocket? = null
        @Volatile private var client: LocalSocket? = null
        @Volatile private var out: OutputStream? = null
        private var seq = 0

        fun serve() {
            socketFile.parentFile?.mkdirs()
            socketFile.delete()
            val listener = LocalServerSocket(socketFile.absolutePath)
            server = listener
            while (running.get() && id in channels) {
                val accepted = try {
                    listener.accept()
                } catch (e: Exception) {
                    break
                }
                attach(accepted)
                readLoop(accepted)
                detach()
            }
        }

        private fun attach(socket: LocalSocket) {
            client = socket
            out = socket.outputStream
            send(
                HalProtocol.T_HELLO,
                HalProtocol.caps(capabilities()).let {
                    // 音频格式放在 caps 里，客机据此决定 AudioTrack/AudioRecord 参数。
                    it
                }
            )
            report("${HalProtocol.channelName(id)}：客机已连接")
            when (id) {
                HalProtocol.CH_AUDIO_IN -> if (!policy.mocks(GuestDevice.MIC)) startMicrophone()
                HalProtocol.CH_SENSORS -> startSensors()
            }
        }

        private fun detach() {
            runCatching { out?.close() }
            runCatching { client?.close() }
            out = null
            client = null
            report("${HalProtocol.channelName(id)}：客机断开")
        }

        private fun readLoop(socket: LocalSocket) {
            val decoder = HalProtocol.Decoder()
            val buffer = ByteArray(64 * 1024)
            val input: InputStream = socket.inputStream
            while (running.get()) {
                val read = try {
                    input.read(buffer)
                } catch (e: Exception) {
                    -1
                }
                if (read <= 0) break
                val frames = try {
                    decoder.feed(buffer, 0, read)
                } catch (e: HalProtocol.MalformedFrameException) {
                    report("${HalProtocol.channelName(id)}：${e.message}")
                    break
                }
                frames.forEach { handle(it) }
            }
        }

        fun send(type: Int, payload: ByteArray) {
            val stream = out ?: return
            synchronized(this) {
                val bytes = HalProtocol.frame(id, type, payload, seq++)
                try {
                    stream.write(bytes)
                    stream.flush()
                } catch (e: Exception) {
                    report("${HalProtocol.channelName(id)}：发送失败 ${e.message}")
                }
            }
        }

        fun close() {
            runCatching { server?.close() }
            runCatching { client?.close() }
            socketFile.delete()
        }
    }

    private fun startChannel(channel: Int) {
        val ch = Channel(channel)
        channels[channel] = ch
        val thread = Thread({ runCatching { ch.serve() }.onFailure { Log.w(TAG, "channel $channel 退出", it) } },
            "hal-${HalProtocol.channelName(channel)}")
        thread.isDaemon = true
        threads += thread
        thread.start()
    }

    private fun handle(frame: HalProtocol.Frame) {
        when (frame.type) {
            HalProtocol.T_PING -> channels[frame.channel]?.send(HalProtocol.T_PONG, frame.payload)
            HalProtocol.T_BYE -> channels[frame.channel]?.close()
            HalProtocol.T_AUDIO_PCM -> play(frame.payload)
            HalProtocol.T_CAMERA_REQUEST ->
                if (policy.mocks(GuestDevice.CAMERA)) {
                    channels[frame.channel]?.send(
                        HalProtocol.T_ERROR,
                        "camera:mock（策略要求模拟，未接真实相机）".toByteArray(Charsets.UTF_8)
                    )
                } else {
                    camera?.capture()
                }
            HalProtocol.T_ERROR -> report("客机报错：${String(frame.payload, Charsets.UTF_8)}")
            else -> Unit
        }
    }

    private fun capabilities(): List<String> {
        val canRecord = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val canCamera = context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        return listOf(
            "proto=1",
            "policy=" + policy.serialize().ifEmpty { "all-real" },
            "audio-out=48000/2/16",
            "audio-in=" + if (canRecord) "48000/1/16" else "denied",
            "camera=" + if (canCamera && cameraSupported()) "jpeg" else "off",
            "sensors=" + if (sensorSupported()) "accel+gyro+light+proximity" else "off"
        )
    }

    private fun report(line: String) {
        synchronized(statusLines) {
            val key = line.substringBefore('：')
            statusLines[key] = line
        }
        onStatus(line)
    }

    // ---- 音频 ----

    private fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val track = speaker ?: runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(AudioTrack.getMinBufferSize(
                    48000,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(48_000))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { it.play() }
        }.getOrNull() ?: run {
            report("音频输出：AudioTrack 创建失败")
            return
        }
        speaker = track
        runCatching { track.write(pcm, 0, min(pcm.size, 64 * 1024)) }
    }

    private fun startMicrophone() {
        if (microphone != null) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            report("音频输入：没有录音权限")
            return
        }
        val min = AudioRecord.getMinBufferSize(
            48000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(min.coerceAtLeast(9600))
                .build()
        }.getOrNull() ?: run {
            report("音频输入：AudioRecord 创建失败")
            return
        }
        microphone = record
        runCatching { record.startRecording() }
        val thread = Thread({
            val buffer = ByteArray(960 * 2) // 20 ms mono 16-bit
            while (running.get() && microphone === record) {
                val read = try {
                    record.read(buffer, 0, buffer.size)
                } catch (e: Exception) {
                    -1
                }
                if (read <= 0) break
                channels[HalProtocol.CH_AUDIO_IN]?.send(
                    HalProtocol.T_AUDIO_PCM,
                    buffer.copyOf(read)
                )
            }
            runCatching { record.stop(); record.release() }
        }, "hal-mic")
        thread.isDaemon = true
        threads += thread
        thread.start()
        report("音频输入：已开始采集")
    }

    // ---- 传感器 ----

    private fun sensorSupported(): Boolean =
        (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager) != null

    private fun startSensors() {
        if (policy.mocks(GuestDevice.SENSORS)) {
            startMockSensors()
            return
        }
        if (sensors == null) sensors = SensorSource().also { it.start() }
    }

    /** MOCK：通道开着，数据是恒定的假样本，让依赖传感器的应用能跑通。 */
    private fun startMockSensors() {
        if (mockSensors != null) return
        val thread = Thread {
            while (running.get()) {
                val now = System.nanoTime()
                channels[HalProtocol.CH_SENSORS]?.send(HalProtocol.T_SENSOR, policy.mockSensorSample(now))
                Thread.sleep(200)
            }
        }
        thread.isDaemon = true
        mockSensors = thread
        report("传感器：模拟模式（静止平放）")
        thread.start()
    }

    private inner class SensorSource : SensorEventListener {
        private val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        private var accel: FloatArray? = null
        private var gyro: FloatArray? = null
        private var lux: Float? = null
        private var proximity: Float? = null
        private var running = false
        private var pusher: Thread? = null

        fun start() {
            val m = manager ?: run {
                report("传感器：系统没有 SensorManager")
                return
            }
            val a = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val g = m.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val l = m.getDefaultSensor(Sensor.TYPE_LIGHT)
            val p = m.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            if (a == null && g == null) {
                report("传感器：本机没有加速度计/陀螺仪")
                return
            }
            running = true
            a?.let { m.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            g?.let { m.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            l?.let { m.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            p?.let { m.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            val thread = Thread({
                while (running) {
                    val payload = HalProtocol.sensorSample(
                        accel, gyro, lux, proximity, System.nanoTime()
                    )
                    channels[HalProtocol.CH_SENSORS]?.send(HalProtocol.T_SENSOR, payload)
                    try {
                        Thread.sleep(20)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }, "hal-sensors")
            thread.isDaemon = true
            pusher = thread
            thread.start()
            report("传感器：已按 50 Hz 推送")
        }

        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> accel = event.values.copyOf(3)
                Sensor.TYPE_GYROSCOPE -> gyro = event.values.copyOf(3)
                Sensor.TYPE_LIGHT -> lux = event.values.firstOrNull()
                Sensor.TYPE_PROXIMITY -> proximity = event.values.firstOrNull()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        fun close() {
            running = false
            pusher?.interrupt()
            runCatching { manager?.unregisterListener(this) }
        }
    }

    // ---- 相机 ----

    private fun cameraSupported(): Boolean = runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        manager.cameraIdList.isNotEmpty()
    }.getOrDefault(false)

    private inner class CameraSource {
        private val handlerThread = HandlerThread("hal-camera").apply { start() }
        private val handler = Handler(handlerThread.looper)
        private var device: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var reader: ImageReader? = null
        private var pending = false

        fun open(): Boolean {
            if (device != null) return true
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                report("相机：没有相机权限")
                return false
            }
            val id = runCatching { manager.cameraIdList.firstOrNull() }.getOrNull() ?: run {
                report("相机：本机没有摄像头")
                return false
            }
            val imageReader = ImageReader.newInstance(1280, 720, android.graphics.ImageFormat.JPEG, 2)
            reader = imageReader
            imageReader.setOnImageAvailableListener({ source ->
                val image = source.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val buffer = image.planes.first().buffer
                    val jpeg = ByteArray(buffer.remaining())
                    buffer.get(jpeg)
                    channels[HalProtocol.CH_CAMERA]?.send(HalProtocol.T_CAMERA_JPEG, jpeg)
                } finally {
                    image.close()
                    pending = false
                }
            }, handler)
            var opened = false
            val latch = java.util.concurrent.CountDownLatch(1)
            runCatching {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        opened = true
                        runCatching {
                            camera.createCaptureSession(
                                listOf(imageReader.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(s: CameraCaptureSession) {
                                        session = s
                                    }

                                    override fun onConfigureFailed(s: CameraCaptureSession) {
                                        report("相机：会话配置失败")
                                    }
                                },
                                handler
                            )
                        }.onFailure { report("相机：${it.message}") }
                        latch.countDown()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        device = null
                        latch.countDown()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        report("相机：打开失败 $error")
                        camera.close()
                        device = null
                        latch.countDown()
                    }
                }, handler)
            }.onFailure {
                report("相机：${it.message ?: it.javaClass.simpleName}")
                return false
            }
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            return opened
        }

        fun capture() {
            if (pending) return
            handler.post {
                if (!open()) return@post
                val camera = device ?: return@post
                val target = session ?: return@post
                pending = true
                runCatching {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    request.addTarget(reader!!.surface)
                    target.capture(request.build(), null, handler)
                }.onFailure {
                    pending = false
                    report("相机：拍照失败 ${it.message}")
                }
            }
        }

        fun close() {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            session = null
            device = null
            reader = null
            handlerThread.quitSafely()
        }
    }

    private companion object {
        const val TAG = "HalBridge"
    }
}