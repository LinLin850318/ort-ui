package com.ortui.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.fragment.app.Fragment
import com.ortui.OrtApp
import com.ortui.data.RomImporter
import com.ortui.databinding.FragmentImportBinding
import com.ortui.model.RomImportException
import kotlinx.coroutines.launch
import java.util.Locale

class ImportFragment : Fragment() {

    var autoPick: Boolean = false

    private var _binding: FragmentImportBinding? = null
    private val binding get() = _binding!!
    private val app: OrtApp get() = requireActivity().application as OrtApp
    private val report = StringBuilder()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            startImport(uri)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentImportBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnPick.setOnClickListener { pick() }
        binding.dropZone.setOnClickListener { pick() }
        binding.btnDemoImage.setOnClickListener {
            val image = com.ortui.data.DemoFactory.ensureDemo(app.repo, app.caps.primaryAbi)
            appendReport("已生成演示系统：${image.name}")
            ConsoleActivity.open(requireContext(), image.id)
        }

        if (autoPick) {
            autoPick = false
            binding.root.post { pick() }
        }
    }

    private fun pick() {
        runCatching { picker.launch(arrayOf("*/*")) }
            .onFailure { appendReport("无法打开文件选择器：${it.message}") }
    }

    private fun startImport(uri: Uri) {
        report.clear()
        binding.tvReport.text = ""
        binding.progressBox.visibility = View.VISIBLE
        binding.progress.progress = 0
        binding.tvProgress.text = "准备中"
        appendReport("开始处理 ${uri.lastPathSegment?.substringAfterLast('/') ?: "文件"}")

        val importer = RomImporter(requireContext(), app.repo)
        requireActivity().lifecycleScope.launch {
            try {
                val image = importer.import(uri) { pct, message ->
                    requireActivity().runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        binding.progress.progress = pct
                        binding.tvProgress.text = message
                        if (message.startsWith("识别为")) appendReport(message)
                    }
                }
                binding.progress.progress = 100
                binding.tvProgress.text = "完成"
                appendReport(
                    """
                    ── 导入成功 ──
                    名称: ${image.name}
                    类型: ${image.kind.label}
                    架构: ${image.arch}
                    大小: ${com.ortui.data.human(image.sizeBytes)}
                    SHA-256: ${image.sha256.take(32)}…
                    可引导: ${if (image.bootable) "是" else "否"}
                    说明: ${image.note}
                    """.trimIndent()
                )
                if (binding.swAutoStart.isChecked) {
                    if (image.kind == com.ortui.model.ImageKind.DEMO || image.bootable) {
                        ConsoleActivity.open(requireContext(), image.id)
                    }
                }
            } catch (e: RomImportException) {
                binding.tvProgress.text = "未导入"
                binding.progress.progress = 0
                appendReport("── 已拒绝 ──\n${e.message}")
                if (isAdded) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle("这个镜像无法运行")
                        .setMessage(e.message)
                        .setPositiveButton("我知道了", null)
                        .show()
                }
            } catch (e: Exception) {
                binding.tvProgress.text = "导入失败"
                appendReport("导入失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun appendReport(line: String) {
        if (report.isNotEmpty()) report.append('\n')
        report.append(line)
        if (_binding != null) binding.tvReport.text = report.toString()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
