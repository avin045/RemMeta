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
import com.cleanmeta.app.processing.ImageQueueItem
import com.cleanmeta.app.processing.ItemStatus
import com.cleanmeta.app.util.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ImageQueueAdapter(
    private val scope: CoroutineScope,
    private val onViewMeta: (ImageQueueItem) -> Unit,
    private val onShare: (ImageQueueItem) -> Unit,
    private val onRemove: (ImageQueueItem) -> Unit
) : ListAdapter<ImageQueueItem, ImageQueueAdapter.ViewHolder>(DIFF) {

    private val thumbCache = object : LruCache<String, Bitmap>(80) {}

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemImageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ViewHolder(private val binding: ItemImageBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ImageQueueItem) {
            val ctx = binding.root.context
            binding.tvFileName.text = item.fileName

            val ext = if (item.hasBeenScanned || item.status == ItemStatus.DONE) {
                item.format.displayName
            } else {
                item.fileName.substringAfterLast('.', "IMG").uppercase().take(4)
            }
            binding.tvFormatBadge.text = ext

            // Thumbnail with lightweight LRU cache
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

            // Status & Metadata Summary
            when (item.status) {
                ItemStatus.QUEUED -> {
                    val sizeStr = if (item.originalSizeBytes > 0) FormatUtils.formatBytes(item.originalSizeBytes) else "Ready"
                    binding.tvMetaSummary.text = when {
                        item.isScanning -> "$sizeStr • Inspecting metadata…"
                        item.hasBeenScanned && item.removedFieldCount > 0 ->
                            "$sizeStr • ~${FormatUtils.formatBytes(item.removableBytes)} removable"
                        item.hasBeenScanned -> "$sizeStr • No removable metadata"
                        else -> "$sizeStr • Waiting in queue"
                    }
                    binding.tvStatusPill.text = when {
                        item.isScanning -> "Scanning"
                        item.hasBeenScanned && item.hasAiOrProvenance -> "AI Meta"
                        item.hasBeenScanned && item.removedFieldCount > 0 -> "Ready"
                        item.hasBeenScanned -> "Clean"
                        else -> item.stageLabel
                    }
                    val (pillTextCol, pillBgCol) = when {
                        item.isScanning -> R.color.accent_worker_text to R.color.accent_worker_bg
                        item.hasBeenScanned && item.hasAiOrProvenance -> R.color.accent_amber_text to R.color.accent_amber_bg
                        item.hasBeenScanned && item.removedFieldCount == 0 -> R.color.accent_emerald_text to R.color.accent_emerald_bg
                        else -> R.color.text_secondary to R.color.pill_neutral
                    }
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, pillTextCol))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, pillBgCol))
                    binding.progressItem.visibility = if (item.isScanning) View.VISIBLE else View.GONE
                    binding.btnShareItem.visibility = View.GONE
                    binding.btnRemoveItem.visibility = View.VISIBLE

                    // Bottom preview chip under the image
                    binding.tvMetaPreviewChip.text = when {
                        item.isScanning -> "Scanning blocks & fields…"
                        item.hasBeenScanned && item.totalFieldCount > 0 -> buildString {
                            if (item.hasAiOrProvenance) append("C2PA / AI • ")
                            append("${item.removedFieldCount} to remove")
                            if (item.keptFieldCount > 0) append(" • ${item.keptFieldCount} kept")
                        }
                        item.hasBeenScanned -> "No AI / tracking fields found"
                        else -> "Tap VIEW META to inspect"
                    }
                    val chipColor = when {
                        item.hasBeenScanned && item.hasAiOrProvenance -> R.color.accent_amber_text
                        item.hasBeenScanned && item.removedFieldCount > 0 -> R.color.text_secondary
                        item.hasBeenScanned -> R.color.accent_emerald_text
                        else -> R.color.text_muted
                    }
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, chipColor))
                }
                ItemStatus.PROCESSING -> {
                    binding.tvMetaSummary.text = "Worker #${item.workerSlot} • ${item.stageLabel}"
                    binding.tvStatusPill.text = "W${item.workerSlot}"
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_worker_text))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_worker_bg))
                    binding.progressItem.visibility = View.VISIBLE
                    binding.btnShareItem.visibility = View.GONE
                    binding.btnRemoveItem.visibility = View.GONE
                    binding.tvMetaPreviewChip.text = "Cleaning in Worker #${item.workerSlot}…"
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, R.color.accent_worker_text))
                }
                ItemStatus.DONE -> {
                    val summary = buildString {
                        if (item.removedFindingCount > 0) {
                            if (item.hasAiOrProvenance) append("C2PA + ")
                            append("${item.removedFieldCount} stripped")
                        } else {
                            append("Already clean")
                        }
                        if (item.bytesRemoved > 0) {
                            append(" • -${FormatUtils.formatBytes(item.bytesRemoved)}")
                        }
                        append(" • ${item.elapsedMs}ms")
                    }
                    binding.tvMetaSummary.text = summary
                    binding.tvStatusPill.text = when {
                        item.modifiedInPlace && item.verifiedClean -> "Replaced ✓"
                        item.modifiedInPlace -> "Replaced"
                        item.verifiedClean -> "Clean ✓"
                        else -> "Done"
                    }
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_emerald_text))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_emerald_bg))
                    binding.progressItem.visibility = View.GONE
                    binding.btnShareItem.visibility = View.VISIBLE
                    binding.btnRemoveItem.visibility = View.VISIBLE

                    binding.tvMetaPreviewChip.text = buildString {
                        if (item.modifiedInPlace) append("Original overwritten • ")
                        else if (item.verifiedClean) append("Verified ✓ • ")
                        else append("Cleaned • ")
                        append("${item.removedFieldCount} removed")
                        if (item.keptFieldCount > 0) append(" • ${item.keptFieldCount} kept")
                    }
                    binding.tvMetaPreviewChip.setTextColor(ContextCompat.getColor(ctx, R.color.accent_emerald_text))
                }
                ItemStatus.ERROR -> {
                    binding.tvMetaSummary.text = item.errorMessage ?: "Could not process image"
                    binding.tvStatusPill.text = "Error"
                    binding.tvStatusPill.setTextColor(ContextCompat.getColor(ctx, R.color.accent_error_text))
                    binding.tvStatusPill.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.accent_error_bg))
                    binding.progressItem.visibility = View.GONE
                    binding.btnShareItem.visibility = View.GONE
                    binding.btnRemoveItem.visibility = View.VISIBLE
                    binding.tvMetaPreviewChip.text = "Tap VIEW META for details"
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
        private val DIFF = object : DiffUtil.ItemCallback<ImageQueueItem>() {
            override fun areItemsTheSame(oldItem: ImageQueueItem, newItem: ImageQueueItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: ImageQueueItem, newItem: ImageQueueItem): Boolean =
                oldItem == newItem
        }
    }
}
