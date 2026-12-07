package com.ortui.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.ortui.data.human
import com.ortui.databinding.ItemSystemBinding
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage

class RomAdapter(
    private val onClick: (SystemImage) -> Unit,
    private val onLongClick: (SystemImage) -> Unit
) : RecyclerView.Adapter<RomAdapter.Holder>() {

    private var items: List<SystemImage> = emptyList()

    fun submit(list: List<SystemImage>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemSystemBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemSystemBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(image: SystemImage) {
            binding.tvKind.text = image.kind.badge
            binding.tvName.text = image.name
            binding.tvMeta.text = "${image.kind.label} · ${image.arch} · ${human(image.sizeBytes)}"

            val state = when {
                image.kind == ImageKind.DEMO -> "演示"
                !image.bootable -> "仅存档"
                image.kind.runnable -> "就绪"
                else -> "不支持"
            }
            binding.tvState.text = state
            val ok = image.bootable && image.kind.runnable
            binding.tvState.setBackgroundResource(
                if (ok) com.ortui.R.drawable.bg_chip_ok else com.ortui.R.drawable.bg_chip_warn
            )
            binding.tvState.setTextColor(
                binding.root.context.getColor(
                    if (ok) com.ortui.R.color.primary else com.ortui.R.color.tertiary
                )
            )

            binding.root.setOnClickListener { onClick(image) }
            binding.root.setOnLongClickListener {
                onLongClick(image)
                true
            }
        }
    }
}
