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
            "Android（AOSP / LineageOS / GSI）",
            "含 boot 分区的完整镜像，或带分区表的磁盘镜像（.img / .qcow2）。需要 QEMU 引擎已放入应用。",
            "可运行", TONE_OK
        ),
        Row(
            "L",
            "Linux（vmlinuz + initrd + rootfs）",
            "QEMU 直接挂载内核与根文件系统，是最容易跑起来的一类镜像。",
            "可运行", TONE_OK
        ),
        Row(
            "V",
            "厂商 ROM 卡刷包（HyperOS / ColorOS / OriginOS）",
            "官方卡刷包带机型校验与加密分区，只能刷真机，不能作为虚拟机磁盘引导。",
            "部分", TONE_WARN
        ),
        Row(
            "O",
            "Android 官方 OTA 更新包",
            "payload.bin / system.new.dat 需要先转换成磁盘镜像，本应用不做刷机包转换。",
            "不支持", TONE_ERR
        ),
        Row(
            "i",
            "iOS / iPadOS（.ipsw）",
            "系统只在 Apple 设备上合法运行，镜像不对外分发，也没有可用的 ARM 模拟路径。",
            "不支持", TONE_ERR
        ),
        Row(
            "H",
            "HarmonyOS NEXT",
            "系统镜像未开放下载，缺少公开的虚拟化文档与镜像，无法引导。",
            "不支持", TONE_ERR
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
