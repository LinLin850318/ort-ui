package com.ortui.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ortui.OrtApp
import com.ortui.R
import com.ortui.data.human
import com.ortui.databinding.ActivityConsoleBinding
import com.ortui.engine.QemuEngine
import com.ortui.engine.SimulatedEngine
import com.ortui.engine.VmEngine
import com.ortui.engine.VmSession
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage

class ConsoleActivity : AppCompatActivity() {

    private lateinit var binding: ActivityConsoleBinding
    private val app: OrtApp get() = application as OrtApp

    private var image: SystemImage? = null
    private var session: VmSession? = null
    private val sim = SimulatedEngine()
    private val qemu: QemuEngine by lazy { QemuEngine(app.caps) }
    private val log = StringBuilder()
    private var lineCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityConsoleBinding.inflate(layoutInflater)
        setContentView(binding.root)

        image = app.repo.byId(intent.getStringExtra(EXTRA_IMAGE))
        image?.let { img ->
            binding.tvTitle.text = img.name
            binding.tvSub.text = "${img.kind.label} · ${img.arch} · ${human(img.sizeBytes)}"
            append("[ort] 镜像目录 ${img.dir}")
            append("[ort] 主引导文件 ${img.bootDisk.ifBlank { "(无)" }}")
            append("[ort] ${img.note}")
        } ?: run {
            binding.tvTitle.text = "镜像不存在"
            binding.tvSub.text = "可能已被删除"
            binding.btnStart.isEnabled = false
        }

        binding.btnBack.setOnClickListener { finish() }
        binding.btnStart.setOnClickListener { start() }
        binding.btnStop.setOnClickListener { stop() }
        binding.btnCmd.setOnClickListener { copyCommand() }

        binding.btnStop.isEnabled = false
        binding.btnCmd.isEnabled = image != null
    }

    private fun start() {
        val img = image ?: return
        if (session?.running == true) return

        if (!img.kind.runnable) {
            MaterialAlertDialogBuilder(this)
                .setTitle("该镜像无法运行")
                .setMessage(img.note)
                .setPositiveButton("关闭", null)
                .show()
            return
        }

        when {
            img.kind == ImageKind.DEMO -> launch(sim, img)
            qemu.isAvailable() && img.kind.runnable -> {
                com.ortui.qemu.QemuVncActivity.open(this, img.id)
                finish()
            }
            else -> MaterialAlertDialogBuilder(this)
                .setTitle("QEMU 引擎未安装")
                .setMessage(
                    "应用内还没有 qemu-system 二进制，无法启动真实镜像。\n\n" +
                        "你可以先用演示引擎查看控制台流程，或复制启动命令，在已经装好 QEMU 的环境里手动执行。"
                )
                .setPositiveButton("用演示引擎运行") { _, _ -> launch(sim, img) }
                .setNeutralButton("复制命令") { _, _ -> copyCommand() }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun launch(engine: VmEngine, img: SystemImage) {
        log.setLength(0)
        lineCount = 0
        binding.tvLog.text = ""
        append("[ort] 启动 ${engine.name}")
        binding.tvSub.text = "运行中 · ${engine.name}"
        binding.btnStart.isEnabled = false
        binding.btnStop.isEnabled = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        session = engine.launch(
            img,
            onLine = { line -> append(line) },
            onExit = { code ->
                runOnUiThread {
                    append("[ort] 进程结束，退出码 $code")
                    binding.tvSub.text = "已停止"
                    binding.btnStart.isEnabled = true
                    binding.btnStop.isEnabled = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        )
    }

    private fun stop() {
        session?.stop()
        session = null
        binding.tvSub.text = "已停止"
        binding.btnStart.isEnabled = true
        binding.btnStop.isEnabled = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        append("[ort] 已请求停止")
    }

    private fun copyCommand() {
        val img = image ?: return
        val engine: VmEngine = if (img.kind == ImageKind.DEMO) sim else qemu
        val command = engine.command(img)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("qemu", command))
        append("[ort] 启动命令已复制到剪贴板")
    }

    private fun append(raw: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (lineCount++ > 800) {
                log.setLength(0)
                log.append("[ort] 日志过长，已截断\n")
                lineCount = 1
            }
            log.append(raw).append('\n')
            binding.tvLog.text = log.toString()
            binding.logScroll.post {
                binding.logScroll.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    override fun onDestroy() {
        session?.stop()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_IMAGE = "image_id"

        fun open(context: Context, imageId: String) {
            val intent = Intent(context, ConsoleActivity::class.java)
            intent.putExtra(EXTRA_IMAGE, imageId)
            context.startActivity(intent)
        }
    }
}
