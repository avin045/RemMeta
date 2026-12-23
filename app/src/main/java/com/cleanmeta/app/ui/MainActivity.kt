package com.cleanmeta.app.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.cleanmeta.app.R
import com.cleanmeta.app.databinding.ActivityMainBinding
import com.cleanmeta.app.databinding.BottomSheetReportBinding
import com.cleanmeta.app.databinding.BottomSheetRulesBinding
import com.cleanmeta.app.metadata.CleanMode
import com.cleanmeta.app.metadata.MetadataEngine
import com.cleanmeta.app.processing.BatchConfig
import com.cleanmeta.app.processing.ImageProcessor
import com.cleanmeta.app.processing.ImageQueueItem
import com.cleanmeta.app.processing.ItemStatus
import com.cleanmeta.app.util.FormatUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Custom multi-document picker that explicitly requests read + write + persistable URI flags
 * so "Modify original" can overwrite files in-place inside their exact selected folder.
 */
private class OpenMultipleWritableDocuments : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent {
        return super.createIntent(context, input).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ImageQueueAdapter
    private lateinit var processor: ImageProcessor

    private val queue = mutableListOf<ImageQueueItem>()
    private var activeMode: CleanMode = CleanMode.DEEP_CLEAN
    private var activeBatchJob: Job? = null
    private var activeScanJob: Job? = null
    private var activeWorkerSlots: Set<Int> = emptySet()
    private var pendingOverwriteTargets: List<ImageQueueItem> = emptyList()

    private val workerViews by lazy {
        listOf(
            binding.workerSlot1,
            binding.workerSlot2,
            binding.workerSlot3,
            binding.workerSlot4,
            binding.workerSlot5
        )
    }

    // Allows selecting unlimited images with read + write flags for optional in-place overwrite
    private val pickImagesLauncher = registerForActivityResult(
        OpenMultipleWritableDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            addUrisToQueue(uris)
        }
    }

    // Used on Android 11+ when shared MediaStore URIs need user consent for in-place overwrite
    private val mediaStoreWriteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) {
        val targets = pendingOverwriteTargets
        pendingOverwriteTargets = emptyList()
        if (targets.isNotEmpty()) {
            executeCleaningBatch(targets)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        processor = ImageProcessor(applicationContext)

        setupRecyclerView()
        setupControls()
        renderState()
        handleIncomingShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun setupRecyclerView() {
        adapter = ImageQueueAdapter(
            scope = lifecycleScope,
            onViewMeta = { showReportSheet(it) },
            onShare = { shareSingle(it) },
            onRemove = { removeItem(it) }
        )
        binding.rvImages.layoutManager = LinearLayoutManager(this)
        binding.rvImages.adapter = adapter
        binding.rvImages.itemAnimator = null
    }

    private fun setupControls() {
        binding.btnInfoRules.setOnClickListener { showRulesSheet() }
        binding.cardEmptyState.setOnClickListener { openImagePicker() }
        binding.btnSelectEmpty.setOnClickListener { openImagePicker() }

        binding.toggleMode.check(R.id.btnModeDeepClean)
        binding.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            activeMode = when (checkedId) {
                R.id.btnModeDeepClean -> CleanMode.DEEP_CLEAN
                else -> CleanMode.MATCH_ORIGINAL
            }
            binding.tvModeDesc.text = activeMode.shortDescription
            reclassifyQueuedItemsForMode()
        }
        binding.tvModeDesc.text = activeMode.shortDescription

        binding.switchModifyOriginal.setOnCheckedChangeListener { _, isChecked ->
            binding.tvModifyOriginalWarning.visibility = if (isChecked) View.VISIBLE else View.GONE
            renderState()
        }

        binding.btnSecondaryAction.setOnClickListener {
            if (activeBatchJob?.isActive == true) {
                openImagePicker()
            } else if (queue.isNotEmpty() && queue.all { it.status == ItemStatus.DONE }) {
                clearQueue()
            } else {
                openImagePicker()
            }
        }

        binding.btnPrimaryAction.setOnClickListener {
            when {
                activeBatchJob?.isActive == true -> {
                    activeBatchJob?.cancel()
                    Toast.makeText(this, "Stopping batch…", Toast.LENGTH_SHORT).show()
                }
                queue.isEmpty() -> openImagePicker()
                queue.any { it.status == ItemStatus.QUEUED || it.status == ItemStatus.ERROR } -> {
                    startCleaningBatch(queue.filter { it.status == ItemStatus.QUEUED || it.status == ItemStatus.ERROR })
                }
                queue.any { it.status == ItemStatus.DONE && it.cleanedUri != null } -> {
                    shareAllCleaned()
                }
                else -> openImagePicker()
            }
        }

        binding.btnClearQueue.setOnClickListener { clearQueue() }
        binding.btnAddMore.setOnClickListener { openImagePicker() }
    }

    private fun reclassifyQueuedItemsForMode() {
        var changed = false
        for (i in queue.indices) {
            val item = queue[i]
            if (item.status == ItemStatus.QUEUED && item.hasBeenScanned) {
                val iccKeys = item.findings
                    .filter { it.category == com.cleanmeta.app.metadata.MetadataCategory.ICC_PROFILE }
                    .map { it.blockKey }
                    .toSet()
                val updatedKept = if (activeMode == CleanMode.MATCH_ORIGINAL) {
                    item.keptBlockKeys + iccKeys
                } else {
                    item.keptBlockKeys - iccKeys
                }
                val updatedFindings = item.findings.map { f ->
                    f.copy(removed = f.blockKey !in updatedKept)
                }
                queue[i] = item.copy(
                    findings = updatedFindings,
                    keptBlockKeys = updatedKept,
                    stageLabel = if (updatedFindings.any { it.removed }) "Ready" else "Clean"
                )
                changed = true
            }
        }
        if (changed) {
            adapter.submitList(queue.toList())
            updateStatsHeader()
        }
    }

    private fun openImagePicker() {
        pickImagesLauncher.launch(arrayOf("image/*"))
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) uris.add(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) uris.addAll(list)
            }
        }
        if (uris.isNotEmpty()) {
            addUrisToQueue(uris)
        }
    }

    private fun addUrisToQueue(uris: List<Uri>) {
        lifecycleScope.launch {
            val newItems = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    } catch (_: Exception) {
                        try {
                            contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (_: Exception) {
                            // Temporary share URIs don't support persistable permissions; safe to ignore
                        }
                    }
                    val (name, size) = FormatUtils.getFileNameAndSize(this@MainActivity, uri)
                    ImageQueueItem(
                        id = UUID.randomUUID().toString(),
                        sourceUri = uri,
                        fileName = name,
                        originalSizeBytes = size
                    )
                }
            }
            queue.addAll(newItems)
            adapter.submitList(queue.toList())
            renderState()
            inspectNewItemsInParallel(newItems)
        }
    }

    private fun inspectNewItemsInParallel(items: List<ImageQueueItem>) {
        if (items.isEmpty()) return
        val modeSnapshot = activeMode
        activeScanJob = lifecycleScope.launch {
            processor.inspectBatch(
                items = items,
                mode = modeSnapshot,
                    onItemUpdated = { updated ->
                        runOnUiThread {
                            val idx = queue.indexOfFirst { it.id == updated.id }
                            if (idx >= 0 && queue[idx].status == ItemStatus.QUEUED) {
                                val existingKept = queue[idx].keptBlockKeys
                                val alignedFindings = if (updated.hasBeenScanned) {
                                    MetadataEngine.reclassifyForMode(updated.findings, activeMode, existingKept)
                                } else updated.findings
                                queue[idx] = updated.copy(
                                    findings = alignedFindings,
                                    keptBlockKeys = existingKept
                                )
                                adapter.submitList(queue.toList())
                                updateStatsHeader()
                            }
                        }
                    }
                )
        }
    }

    private fun removeItem(item: ImageQueueItem) {
        if (item.status == ItemStatus.PROCESSING) return
        queue.removeAll { it.id == item.id }
        adapter.submitList(queue.toList())
        renderState()
    }

    private fun clearQueue() {
        if (activeBatchJob?.isActive == true) return
        activeScanJob?.cancel()
        queue.clear()
        adapter.submitList(emptyList())
        renderState()
    }

    private fun startCleaningBatch(targets: List<ImageQueueItem>) {
        if (targets.isEmpty() || activeBatchJob?.isActive == true) return
        val modifyOriginal = binding.switchModifyOriginal.isChecked
        if (!modifyOriginal) {
            executeCleaningBatch(targets)
            return
        }

        val count = targets.size
        MaterialAlertDialogBuilder(this)
            .setTitle("Modify original file${if (count == 1) "" else "s"}?")
            .setMessage("This will strip metadata and overwrite $count image${if (count == 1) "" else "s"} directly inside the same selected folder. This cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Overwrite") { _, _ ->
                maybeRequestMediaStoreWriteThenRun(targets)
            }
            .show()
    }

    private fun maybeRequestMediaStoreWriteThenRun(targets: List<ImageQueueItem>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mediaUris = targets.map { it.sourceUri }.filter { uri ->
                uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY
            }
            if (mediaUris.isNotEmpty()) {
                try {
                    pendingOverwriteTargets = targets
                    val pendingIntent = MediaStore.createWriteRequest(contentResolver, mediaUris)
                    mediaStoreWriteLauncher.launch(
                        IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                    )
                    return
                } catch (_: Exception) {
                    pendingOverwriteTargets = emptyList()
                }
            }
        }
        executeCleaningBatch(targets)
    }

    private fun executeCleaningBatch(targets: List<ImageQueueItem>) {
        if (targets.isEmpty() || activeBatchJob?.isActive == true) return
        activeScanJob?.cancel()

        val config = BatchConfig(
            mode = activeMode,
            autoBakeOrientation = binding.switchAutoRotate.isChecked,
            modifyOriginal = binding.switchModifyOriginal.isChecked,
            parallelism = BatchConfig.PARALLEL_WORKERS
        )

        activeBatchJob = lifecycleScope.launch {
            renderState()
            try {
                processor.processBatch(
                    items = targets,
                    config = config,
                    onWorkerSlotsChanged = { slots ->
                        runOnUiThread {
                            activeWorkerSlots = slots
                            updateWorkerPills()
                            updateStatsHeader()
                        }
                    },
                    onItemUpdated = { updated ->
                        runOnUiThread {
                            val idx = queue.indexOfFirst { it.id == updated.id }
                            if (idx >= 0) {
                                queue[idx] = updated
                                adapter.submitList(queue.toList())
                                updateStatsHeader()
                            }
                        }
                    }
                )
            } finally {
                activeWorkerSlots = emptySet()
                activeBatchJob = null
                renderState()
                val doneItems = targets.mapNotNull { target ->
                    queue.firstOrNull { it.id == target.id && it.status == ItemStatus.DONE }
                }
                val overwrittenCount = doneItems.count { it.modifiedInPlace }
                val copyCount = doneItems.size - overwrittenCount
                val totalSaved = doneItems.sumOf { it.bytesRemoved }
                if (doneItems.isNotEmpty()) {
                    val message = when {
                        overwrittenCount > 0 && copyCount == 0 ->
                            "Modified $overwrittenCount original(s) in-place • Removed ${FormatUtils.formatBytes(totalSaved)}"
                        overwrittenCount > 0 && copyCount > 0 ->
                            "Modified $overwrittenCount original(s), saved $copyCount copy(s) • -${FormatUtils.formatBytes(totalSaved)}"
                        else ->
                            "Cleaned ${doneItems.size} image(s) • Saved ${FormatUtils.formatBytes(totalSaved)} in Pictures/RemMeta"
                    }
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun renderState() {
        val hasItems = queue.isNotEmpty()
        binding.cardEmptyState.visibility = if (hasItems) View.GONE else View.VISIBLE
        binding.cardWorkerBar.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.rvImages.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.layoutQueueHeader.visibility = if (hasItems) View.VISIBLE else View.GONE

        val running = activeBatchJob?.isActive == true
        val pendingCount = queue.count { it.status == ItemStatus.QUEUED || it.status == ItemStatus.ERROR }
        val doneCount = queue.count { it.status == ItemStatus.DONE }
        val modifyOriginal = binding.switchModifyOriginal.isChecked

        binding.toggleMode.isEnabled = !running
        binding.switchAutoRotate.isEnabled = !running
        binding.switchModifyOriginal.isEnabled = !running
        binding.btnClearQueue.isEnabled = !running

        binding.btnSecondaryAction.text = when {
            !running && hasItems && pendingCount == 0 && doneCount > 0 -> "Clear"
            else -> "Add Images"
        }

        binding.btnPrimaryAction.text = when {
            running -> "Cancel"
            !hasItems -> "Select Images"
            pendingCount > 0 && modifyOriginal -> "Overwrite $pendingCount Original${if (pendingCount == 1) "" else "s"}"
            pendingCount > 0 -> "Clean $pendingCount Image${if (pendingCount == 1) "" else "s"}"
            doneCount > 0 -> "Share All ($doneCount)"
            else -> "Select Images"
        }

        updateWorkerPills()
        updateStatsHeader()
    }

    private fun updateWorkerPills() {
        val activeColor = ContextCompat.getColor(this, R.color.accent_worker_solid)
        val idleColor = ContextCompat.getColor(this, R.color.pill_neutral)
        val activeText = ContextCompat.getColor(this, R.color.white)
        val idleText = ContextCompat.getColor(this, R.color.text_muted)

        workerViews.forEachIndexed { index, view ->
            val slot = index + 1
            val isActive = slot in activeWorkerSlots
            view.backgroundTintList = ColorStateList.valueOf(if (isActive) activeColor else idleColor)
            view.setTextColor(if (isActive) activeText else idleText)
            view.text = if (isActive) "W$slot ●" else "W$slot"
        }
    }

    private fun updateStatsHeader() {
        val total = queue.size
        val done = queue.count { it.status == ItemStatus.DONE }
        val errors = queue.count { it.status == ItemStatus.ERROR }
        val totalStripped = queue.sumOf { it.bytesRemoved }
        val totalStrippedFields = queue.filter { it.status == ItemStatus.DONE }.sumOf { it.removedFieldCount }
        val totalRemovableBytes = queue.filter { it.status == ItemStatus.QUEUED }.sumOf { it.removableBytes }
        val totalRemovableFields = queue.filter { it.status == ItemStatus.QUEUED }.sumOf { it.removedFieldCount }
        val progress = if (total == 0) 0 else ((done + errors) * 100) / total

        binding.progressBatch.setProgressCompat(progress, true)
        binding.tvBatchProgress.text = when {
            activeWorkerSlots.isNotEmpty() -> "$done / $total cleaned • ${activeWorkerSlots.size} active"
            done == total && total > 0 -> "All $total cleaned • Verified ✓"
            else -> "$done / $total cleaned • Ready"
        }
        binding.tvBatchSaved.text = when {
            done > 0 -> "${FormatUtils.formatBytes(totalStripped)} stripped • $totalStrippedFields fields"
            totalRemovableFields > 0 -> "~${FormatUtils.formatBytes(totalRemovableBytes)} • $totalRemovableFields to remove"
            else -> "0 B stripped • 0 fields"
        }
        binding.tvQueueCount.text = "Queue ($total)"
    }

    private fun shareSingle(item: ImageQueueItem) {
        val uri = item.cleanedUri ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = item.format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "Share cleaned image"))
    }

    private fun shareAllCleaned() {
        val uris = ArrayList(queue.mapNotNull { it.cleanedUri })
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            val single = queue.firstOrNull { it.cleanedUri != null } ?: return
            shareSingle(single)
            return
        }
        val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, "Share ${uris.size} cleaned images"))
    }

    private fun showReportSheet(item: ImageQueueItem) {
        // Always grab the latest snapshot from the live queue
        var current = queue.firstOrNull { it.id == item.id } ?: item
        val dialog = BottomSheetDialog(this)
        val sheet = BottomSheetReportBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)

        val isDone = current.status == ItemStatus.DONE
        var activeFilter = "all"

        // Thumbnail
        sheet.ivReportThumb.setImageResource(R.drawable.ic_image_placeholder)
        lifecycleScope.launch(Dispatchers.IO) {
            val bmp = FormatUtils.loadThumbnail(this@MainActivity, current.sourceUri, 128)
            if (bmp != null) {
                withContext(Dispatchers.Main) {
                    sheet.ivReportThumb.setImageBitmap(bmp)
                }
            }
        }

        // Fixed header values
        sheet.tvReportTitle.text = current.fileName
        sheet.tvReportModeBadge.text = if (isDone) "Done" else "All Checked"

        fun updateSheetChrome() {
            sheet.tvReportSubtitle.text = when {
                isDone -> "${current.format.displayName} • ${FormatUtils.formatBytes(current.originalSizeBytes)} → ${FormatUtils.formatBytes(current.cleanedSizeBytes)} (-${FormatUtils.formatBytes(current.bytesRemoved)})"
                current.hasBeenScanned -> "${current.format.displayName} • ${FormatUtils.formatBytes(current.originalSizeBytes)} • ~${FormatUtils.formatBytes(current.removableBytes)} selected to remove"
                else -> "${FormatUtils.formatBytes(current.originalSizeBytes)} • Inspecting metadata…"
            }

            // 3-stat tiles
            sheet.tvStatFound.text = current.totalFieldCount.toString()
            sheet.tvStatRemove.text = current.removedFieldCount.toString()
            sheet.tvStatKeep.text = current.keptFieldCount.toString()
            sheet.tvStatRemoveLabel.text = if (isDone) "REMOVED" else "WILL REMOVE"
            sheet.tvStatKeepLabel.text = if (isDone) "KEPT" else "WILL KEEP"

            // Verification / instructions banner
            sheet.tvReportVerification.text = when {
                isDone && current.verifiedClean && current.keptFindingCount > 0 ->
                    "Cleaned ✓ — kept ${current.keptFindingCount} selected block(s)"
                isDone && current.verifiedClean ->
                    "Verified Clean — 0 AI / tracking fields remaining"
                isDone -> "Cleaned (${current.remainingFindings.size} item(s) remaining)"
                current.isScanning -> "Scanning image metadata…"
                current.totalFindingCount > 0 -> "All checked by default — uncheck anything you want to keep"
                current.hasBeenScanned -> "Already Clean — no AI or tracking metadata found"
                else -> "Waiting to scan metadata"
            }
            sheet.tvReportMethod.text = when {
                isDone -> "${current.methodLabel} • ${current.elapsedMs}ms • ${current.savedLocationLabel.ifEmpty { "Saved in Pictures/RemMeta" }}"
                current.hasBeenScanned -> "${current.removedFindingCount} of ${current.totalFindingCount} block(s) checked • ${FormatUtils.formatBytes(current.removableBytes)} will be removed"
                else -> "Tap Clean to strip metadata losslessly"
            }

            // Filter tab counts
            sheet.btnFilterAll.text = "All (${current.totalFindingCount})"
            sheet.btnFilterRemove.text = "${if (isDone) "Removed" else "Will Remove"} (${current.removedFindingCount})"
            sheet.btnFilterKeep.text = "${if (isDone) "Kept" else "Will Keep"} (${current.keptFindingCount})"

            // Footer action button
            if (isDone && current.cleanedUri != null) {
                sheet.btnReportPrimary.text = "Share Clean"
                sheet.btnReportPrimary.isEnabled = true
                sheet.btnReportPrimary.setOnClickListener {
                    dialog.dismiss()
                    shareSingle(current)
                }
            } else if (current.hasBeenScanned && current.removedFindingCount == 0 && current.totalFindingCount > 0) {
                sheet.btnReportPrimary.text = "Nothing to Remove"
                sheet.btnReportPrimary.isEnabled = false
            } else {
                sheet.btnReportPrimary.text = if (binding.switchModifyOriginal.isChecked) "Overwrite Original" else "Clean This Image"
                sheet.btnReportPrimary.isEnabled = activeBatchJob?.isActive != true && current.status != ItemStatus.PROCESSING
                sheet.btnReportPrimary.setOnClickListener {
                    dialog.dismiss()
                    startCleaningBatch(listOf(current))
                }
            }
        }

        fun renderFindings() {
            val container = sheet.layoutFindingsList
            container.removeAllViews()

            val visibleFindings = when (activeFilter) {
                "remove" -> current.findings.filter { it.removed }
                "keep" -> current.findings.filter { !it.removed }
                else -> current.findings
            }

            if (visibleFindings.isEmpty()) {
                val emptyMsg = TextView(this).apply {
                    text = when {
                        !current.hasBeenScanned && !isDone -> "Scanning metadata blocks right now. Please reopen in a moment."
                        activeFilter == "remove" -> "No metadata blocks are checked for removal. Open All or Will Keep to check items."
                        activeFilter == "keep" -> "Nothing is kept — all metadata blocks are checked to be removed."
                        else -> "No AI, C2PA, EXIF, XMP, IPTC, text, comment, or trailing metadata blocks were found."
                    }
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    textSize = 12.5f
                    setPadding(8, 28, 8, 28)
                    gravity = Gravity.CENTER
                }
                container.addView(emptyMsg)
                return
            }

            val dp = resources.displayMetrics.density
            fun px(value: Int): Int = (value * dp).toInt()

            visibleFindings.forEach { finding ->
                val block = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_surface_card)
                    setPadding(px(12), px(10), px(12), px(12))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(10) }
                }

                // Header row: interactive CheckBox (pre-clean) + marker + status pill
                val headerRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                fun toggleBlockSelection(checkedRemove: Boolean) {
                    val newKept = current.keptBlockKeys.toMutableSet()
                    if (checkedRemove) {
                        newKept.remove(finding.blockKey)
                    } else {
                        newKept.add(finding.blockKey)
                    }
                    val newFindings = current.findings.map { f ->
                        if (f.blockKey == finding.blockKey) f.copy(removed = checkedRemove) else f
                    }
                    current = current.copy(
                        keptBlockKeys = newKept,
                        findings = newFindings,
                        stageLabel = if (newFindings.any { it.removed }) "Ready" else "Keep All"
                    )
                    val idx = queue.indexOfFirst { it.id == current.id }
                    if (idx >= 0) {
                        queue[idx] = current
                        adapter.submitList(queue.toList())
                        updateStatsHeader()
                    }
                    updateSheetChrome()
                    renderFindings()
                }

                if (!isDone) {
                    val checkBox = com.google.android.material.checkbox.MaterialCheckBox(this).apply {
                        isChecked = finding.removed
                        buttonTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (finding.removed) R.color.accent_amber_text else R.color.brand_primary
                            )
                        )
                        minimumWidth = 0
                        minWidth = 0
                        setPadding(0, 0, px(6), 0)
                        setOnCheckedChangeListener { _, isChecked ->
                            toggleBlockSelection(isChecked)
                        }
                    }
                    headerRow.addView(checkBox)
                }

                val markerTv = TextView(this).apply {
                    text = finding.marker
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val statusPill = TextView(this).apply {
                    val label = when {
                        finding.removed && isDone -> "REMOVED"
                        finding.removed -> "WILL REMOVE"
                        isDone -> "KEPT"
                        else -> "WILL KEEP"
                    }
                    text = label
                    textSize = 9.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_pill)
                    val bgRes = if (finding.removed) R.color.accent_amber_bg else R.color.accent_emerald_bg
                    val fgRes = if (finding.removed) R.color.accent_amber_text else R.color.accent_emerald_text
                    backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, bgRes))
                    setTextColor(ContextCompat.getColor(this@MainActivity, fgRes))
                    setPadding(px(8), px(3), px(8), px(3))
                }
                headerRow.addView(markerTv)
                headerRow.addView(statusPill)
                if (!isDone) {
                    headerRow.setOnClickListener { toggleBlockSelection(!finding.removed) }
                }
                block.addView(headerRow)

                // Subheader: category + byte size
                val subTv = TextView(this).apply {
                    text = "${finding.category.title}  •  ${FormatUtils.formatBytes(finding.sizeBytes.toLong())}"
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                    setPadding(0, px(3), 0, px(8))
                }
                block.addView(subTv)

                // Key/value table rows with subtle dividers
                finding.fields.forEachIndexed { idx, (key, value) ->
                    val divider = View(this).apply {
                        setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.border_subtle))
                        alpha = 0.55f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            px(1)
                        )
                    }
                    block.addView(divider)

                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, px(6), 0, if (idx == finding.fields.lastIndex) px(1) else px(6))
                    }
                    val keyTv = TextView(this).apply {
                        text = key
                        textSize = 11.5f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.42f)
                        setPadding(0, 0, px(8), 0)
                    }
                    val valTv = TextView(this).apply {
                        text = value
                        textSize = 11.5f
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.58f)
                    }
                    row.addView(keyTv)
                    row.addView(valTv)
                    block.addView(row)
                }

                container.addView(block)
            }
        }

        updateSheetChrome()
        sheet.toggleReportFilter.check(R.id.btnFilterAll)
        renderFindings()
        sheet.toggleReportFilter.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            activeFilter = when (checkedId) {
                R.id.btnFilterRemove -> "remove"
                R.id.btnFilterKeep -> "keep"
                else -> "all"
            }
            renderFindings()
        }

        sheet.btnReportClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun showRulesSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = BottomSheetRulesBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)
        sheet.btnRulesClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }
}
