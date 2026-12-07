package com.ortui.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.ortui.R
import com.ortui.databinding.FragmentSupportBinding
import com.ortui.databinding.ItemSupportBinding

class SupportFragment : Fragment() {

    private var _binding: FragmentSupportBinding? = null
    private val binding get() = _binding!!

    private data class Row(
        val badge: String,
        val title: String,
        val desc: String,
        val state: String,
        val tone: Int
    )

    private val rows = listOf(
        Row(
            "A",
            "Android（AOSP / LineageOS / GSI，目标 API 37）",
            "建议使用已预置 Magisk（root）与 LSPosed（LSP）的原生安卓镜像，或由用户在可写系统中自行刷入；导入完整可引导镜像（.img/.qcow2，或含 boot+system 的包）后通过 QEMU 虚拟机运行（最低宿主 Android 12）。",
            "虚拟机", TONE_OK
        ),
        Row(
            "L",
            "Linux（vmlinuz + initrd + rootfs）",
            "QEMU 直接加载内核与根文件系统，适合作为辅助系统或工具环境。",
            "虚拟机", TONE_OK
        ),
        Row(
            "V",
            "厂商定制 ROM（HyperOS / ColorOS / OriginOS 等）",
            "通过虚拟机方案尝试运行：若提供可用磁盘镜像或可引导镜像文件可尝试启动；纯卡刷包仍可能无法引导。",
            "虚拟机尝试", TONE_WARN
        ),
        Row(
            "i",
            "iOS（按虚拟机方案尝试）",
            "不提供官方 IPSW 分发；若你拥有可虚拟化的磁盘镜像，可导入后尝试以 QEMU 启动，实际可用性取决于镜像与驱动。",
            "虚拟机尝试", TONE_WARN
        ),
        Row(
            "H",
            "HarmonyOS / HarmonyOS NEXT（按虚拟机方案尝试）",
            "无官方公开虚拟化镜像；若你有可引导的磁盘/分区镜像可尝试导入虚拟机启动，成功与否视镜像而定。",
            "虚拟机尝试", TONE_WARN
        )
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSupportBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.supportList.removeAllViews()
        rows.forEach { row ->
            val item = ItemSupportBinding.inflate(layoutInflater, binding.supportList, false)
            item.tvBadge.text = row.badge
            item.tvName.text = row.title
            item.tvDesc.text = row.desc
            item.tvState.text = row.state
            when (row.tone) {
                TONE_OK -> {
                    item.tvState.setBackgroundResource(R.drawable.bg_chip_ok)
                    item.tvState.setTextColor(requireContext().getColor(R.color.primary))
                }
                TONE_WARN -> {
                    item.tvState.setBackgroundResource(R.drawable.bg_chip_warn)
                    item.tvState.setTextColor(requireContext().getColor(R.color.tertiary))
                }
                else -> {
                    item.tvState.setBackgroundResource(R.drawable.bg_chip_err)
                    item.tvState.setTextColor(requireContext().getColor(R.color.danger))
                }
            }
            binding.supportList.addView(item.root)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val TONE_OK = 0
        private const val TONE_WARN = 1
        private const val TONE_ERR = 2
    }
}
