package com.cleanmeta.app.ui

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cleanmeta.app.R
import com.cleanmeta.app.databinding.ItemImageBinding
import com.cleanmeta.app.processing.CopyTargetItem
import com.cleanmeta.app.processing.ItemStatus
import com.cleanmeta.app.util.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CopyTargetAdapter(
    private val scope: CoroutineScope,
    private val onViewMeta: (CopyTargetItem) -> Unit,
    private val onShare: (CopyTargetItem) -> Unit,
    private val onRemove: (CopyTargetItem) -> Unit
) : ListAdapter<CopyTargetItem, CopyTargetAdapter.ViewHolder>(DIFF) {

    private val thumbCache = object : LruCache<String, Bitmap>(60) {}

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemImageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val binding: ItemImageBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: CopyTargetItem) {
            val ctx = binding.root.context
            binding.tvFileName.text = item.fileName
            binding.tvFormatBadge.text = if (item.status == ItemStatus.DONE) {
                item.format.displayName
            } else {
                item.fileName.substringAfterLast('.', "IMG").uppercase().take(4)
            }

            val cached = thumbCache.get(item.id)
            if (cached != null && !cached.isRecycled) {
                binding.ivThumb.setImageBitmap(cached)
            } else {
                binding.ivThumb.tag = item.id
                binding.ivThumb.setImageResource(R.drawable.ic_image_placeholder)
                scope.launch(Dispatchers.IO) {
                    val bmp = FormatUtils.loadThumbnail(ctx, item.sourceUri)
                    if (bmp != null) {
                        thumbCache.put(item.id, bmp)
                        withContext(Dispatchers.Main) {
                            if (binding.ivThumb.tag == item.id) {
                                binding.ivThumb.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }

            when (item.status) {
                ItemStatus.QUEUED -> {
                    val sz = if (item.originalSizeBytes > 0) FormatUtils.formatBytes(item.originalSizeBytes) else "Ready"
                    binding.tvMetaSummary.text = "$sz • Ready to paste metadata"
                    binding.tvStatusPill.text = "Ready"
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.pill_neutral))
                    binding.progressItem.visibility = View.GONE
                    binding.btnShareItem.visibility = View.GONE
                    binding.btnRemoveItem.visibility = View.VISIBLE
                    binding.tvMetaPreviewChip.text = "Will receive selected source blocks"
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                }
                ItemStatus.PROCESSING -> {
                    binding.tvMetaSummary.text = "Worker #${item.workerSlot} • ${item.stageLabel}"
                    binding.tvStatusPill.text = "W${item.workerSlot}"
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_worker_text))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_worker_bg))
                    binding.progressItem.visibility = View.VISIBLE
                    binding.btnShareItem.visibility = View.GONE
                    binding.btnRemoveItem.visibility = View.GONE
                    binding.tvMetaPreviewChip.text = "Injecting metadata…"
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, R.color.accent_worker_text))
                }
                ItemStatus.DONE -> {
                    binding.tvMetaSummary.text = buildString {
                        append("${item.copiedCount} copied")
                        if (item.skippedCount > 0) append(" • ${item.skippedCount} skipped")
                        append(" • ${FormatUtils.formatBytes(item.outputSizeBytes)}")
                        append(" • ${item.elapsedMs}ms")
                    }
                    binding.tvStatusPill.text = if (item.modifiedInPlace) "Updated ✓" else "Copied ✓"
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_emerald_text))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_emerald_bg))
                    binding.progressItem.visibility = View.GONE
                    binding.btnShareItem.visibility = View.VISIBLE
                    binding.btnRemoveItem.visibility = View.VISIBLE
                    binding.tvMetaPreviewChip.text = item.savedLocationLabel.ifEmpty { "Metadata copied ✓" }
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, R.color.accent_emerald_text))
                }
                ItemStatus.ERROR -> {
                    binding.tvMetaSummary.text = item.errorMessage ?: "Copy failed"
                    binding.tvStatusPill.text = "Error"
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_error_text))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_error_bg))
                    binding.progressItem.visibility = View.GONE
                    binding.btnShareItem.visibility = View.GONE
                    binding.btnRemoveItem.visibility = View.VISIBLE
                    binding.tvMetaPreviewChip.text = "Tap to view details"
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, R.color.accent_error_text))
                }
            }

            binding.btnViewMeta.setOnClickListener { onViewMeta(item) }
            binding.root.setOnClickListener { onViewMeta(item) }
            binding.btnShareItem.setOnClickListener { onShare(item) }
            binding.btnRemoveItem.setOnClickListener { onRemove(item) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<CopyTargetItem>() {
            override fun areItemsTheSame(oldItem: CopyTargetItem, newItem: CopyTargetItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: CopyTargetItem, newItem: CopyTargetItem): Boolean =
                oldItem == newItem
        }
    }
}
