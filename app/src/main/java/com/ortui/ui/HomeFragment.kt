package com.ortui.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.ortui.OrtApp
import com.ortui.R
import com.ortui.data.DemoFactory
import com.ortui.data.human
import com.ortui.databinding.FragmentHomeBinding
import com.ortui.qemu.QemuSelfCheck
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val app: OrtApp get() = requireActivity().application as OrtApp

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val caps = app.caps

        binding.chipSdk.text = "Android ${caps.release} · API ${caps.sdkInt}"
        binding.chipAbi.text = caps.primaryAbi
        binding.chipKvm.text = if (caps.kvmAvailable) "KVM 可用" else "软件模拟"

        binding.tvRam.text = human(caps.totalRamBytes)
        binding.tvStorage.text = human(caps.availableStorageBytes)
        binding.tvKvm.text = if (caps.kvmAvailable) "KVM" else "TCG"
        binding.tvEngine.text = "自检中…"

        binding.btnDemo.setOnClickListener {
            val image = DemoFactory.ensureDemo(app.repo, caps.primaryAbi)
            ConsoleActivity.open(requireContext(), image.id)
        }
        binding.btnPick.setOnClickListener {
            (requireActivity() as MainActivity).openImport(true)
        }
        binding.btnLibrary.setOnClickListener {
            (requireActivity() as MainActivity).openLibrary()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.repo.events.collect { events ->
                    binding.tvRecent.text =
                        if (events.isEmpty()) "暂无记录" else events.take(7).joinToString("\n")
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                QemuSelfCheck.report.collect { report ->
                    binding.tvEngine.text = report?.summary ?: "自检中…"
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
