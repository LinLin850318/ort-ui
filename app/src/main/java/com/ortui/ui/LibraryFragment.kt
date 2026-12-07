package com.ortui.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.ortui.OrtApp
import com.ortui.databinding.FragmentLibraryBinding
import com.ortui.model.SystemImage
import kotlinx.coroutines.launch

class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!
    private val app: OrtApp get() = requireActivity().application as OrtApp

    private lateinit var adapter: RomAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = RomAdapter(
            onClick = { image -> ConsoleActivity.open(requireContext(), image.id) },
            onLongClick = { image -> confirmDelete(image) }
        )
        binding.rvSystems.layoutManager = LinearLayoutManager(requireContext())
        binding.rvSystems.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.repo.images.collect { list ->
                    adapter.submit(list)
                    binding.tvCount.text = "${list.size} 个镜像"
                    binding.emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    binding.rvSystems.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
                }
            }
        }
    }

    private fun confirmDelete(image: SystemImage) {
        if (!isAdded) return
        AlertDialog.Builder(requireContext())
            .setTitle("删除 ${image.name}？")
            .setMessage("会同时删除已解压的文件，无法恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> app.repo.remove(image) }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
