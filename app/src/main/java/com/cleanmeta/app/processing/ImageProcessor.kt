package com.cleanmeta.app.processing

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.cleanmeta.app.metadata.CleanMode
import com.cleanmeta.app.metadata.ImageFormat
import com.cleanmeta.app.metadata.MetadataCopier
import com.cleanmeta.app.metadata.MetadataEngine
import com.cleanmeta.app.metadata.MetadataFinding
import com.cleanmeta.app.metadata.StripOutcome
import com.cleanmeta.app.util.FormatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

enum class ItemStatus {
    QUEUED,
    PROCESSING,
    DONE,
    ERROR
}

data class ImageQueueItem(
    val id: String,
    val sourceUri: Uri,
    val fileName: String,
    val originalSizeBytes: Long,
    val status: ItemStatus = ItemStatus.QUEUED,
    val workerSlot: Int = 0, // 1..5 when actively processing
    val stageLabel: String = "Queued",
    val isScanning: Boolean = false,
    val hasBeenScanned: Boolean = false,
    val format: ImageFormat = ImageFormat.OTHER,
    val cleanedUri: Uri? = null,
    val cleanedSizeBytes: Long = 0L,
    val bytesRemoved: Long = 0L,
    val methodLabel: String = "",
    val elapsedMs: Long = 0L,
    val verifiedClean: Boolean = false,
    val findings: List<MetadataFinding> = emptyList(),
    val remainingFindings: List<MetadataFinding> = emptyList(),
    val keptBlockKeys: Set<String> = emptySet(),
    val modifiedInPlace: Boolean = false,
    val savedLocationLabel: String = "",
    val errorMessage: String? = null
) {
    val totalFindingCount: Int
        get() = findings.size

    val totalFieldCount: Int
        get() = findings.sumOf { it.fields.size.coerceAtLeast(1) }

    val removedFindingCount: Int
        get() = findings.count { it.removed }

    val removedFieldCount: Int
        get() = findings.filter { it.removed }.sumOf { it.fields.size.coerceAtLeast(1) }

    val keptFindingCount: Int
        get() = findings.count { !it.removed }

    val keptFieldCount: Int
        get() = findings.filter { !it.removed }.sumOf { it.fields.size.coerceAtLeast(1) }

    val removableBytes: Long
        get() = findings.filter { it.removed }.sumOf { it.sizeBytes.toLong() }

    val hasAiOrProvenance: Boolean
        get() = findings.any {
            it.category == com.cleanmeta.app.metadata.MetadataCategory.C2PA_JUMBF
        }
}

data class BatchConfig(
    val mode: CleanMode = CleanMode.MATCH_ORIGINAL,
    val autoBakeOrientation: Boolean = true,
    val modifyOriginal: Boolean = false,
    val parallelism: Int = PARALLEL_WORKERS
) {
    companion object {
        const val PARALLEL_WORKERS = 5
    }
}

data class SourceScanResult(
    val uri: Uri,
    val fileName: String,
    val sizeBytes: Long,
    val format: ImageFormat,
    val blocks: List<MetadataCopier.ExtractedBlock>,
    val note: String = ""
)

data class CopyTargetItem(
    val id: String,
    val sourceUri: Uri,
    val fileName: String,
    val originalSizeBytes: Long,
    val status: ItemStatus = ItemStatus.QUEUED,
    val workerSlot: Int = 0,
    val stageLabel: String = "Queued",
    val format: ImageFormat = ImageFormat.OTHER,
    val outputUri: Uri? = null,
    val outputSizeBytes: Long = 0L,
    val copiedCount: Int = 0,
    val skippedCount: Int = 0,
    val skippedReasons: List<String> = emptyList(),
    val resultingFindings: List<MetadataFinding> = emptyList(),
    val modifiedInPlace: Boolean = false,
    val savedLocationLabel: String = "",
    val methodLabel: String = "",
    val elapsedMs: Long = 0L,
    val errorMessage: String? = null
)

data class CopyBatchConfig(
    val clearTargetFirst: Boolean = true,
    val modifyOriginal: Boolean = false,
    val parallelism: Int = BatchConfig.PARALLEL_WORKERS
)

class ImageProcessor(private val context: Context) {

    /**
     * Reads and extracts all copyable metadata blocks from a single source image.
     */
    suspend fun extractSourceMetadata(uri: Uri, fileName: String): SourceScanResult =
        withContext(Dispatchers.IO) {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("Could not open source image")
            val (format, blocks) = MetadataCopier.extract(rawBytes)
            val note = when {
                format == ImageFormat.OTHER ->
                    "Source format has no direct binary metadata container (JPEG, PNG, WebP, GIF supported as source)."
                blocks.isEmpty() -> "No copyable metadata blocks found in this image."
                else -> ""
            }
            SourceScanResult(
                uri = uri,
                fileName = fileName,
                sizeBytes = rawBytes.size.toLong(),
                format = format,
                blocks = blocks,
                note = note
            )
        }

    /**
     * Copies user-selected metadata blocks from a source image into one or more target images
     * with bounded 5-image parallelism. Supports cross-format transfer & HEIC/BMP target conversion.
     */
    suspend fun copyBatch(
        targets: List<CopyTargetItem>,
        selectedBlocks: List<MetadataCopier.ExtractedBlock>,
        config: CopyBatchConfig,
        onWorkerSlotsChanged: (Set<Int>) -> Unit,
        onItemUpdated: (CopyTargetItem) -> Unit
    ) = coroutineScope {
        val maxWorkers = config.parallelism.coerceIn(1, 5)
        val semaphore = Semaphore(permits = maxWorkers)
        val slotMutex = Mutex()
        val activeSlots = linkedSetOf<Int>()

        suspend fun acquireSlot(): Int = slotMutex.withLock {
            val slot = (1..maxWorkers).firstOrNull { it !in activeSlots } ?: 1
            activeSlots.add(slot)
            onWorkerSlotsChanged(activeSlots.toSet())
            slot
        }

        suspend fun releaseSlot(slot: Int) = slotMutex.withLock {
            activeSlots.remove(slot)
            onWorkerSlotsChanged(activeSlots.toSet())
        }

        targets.map { item ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val slot = acquireSlot()
                    try {
                        val started = item.copy(
                            status = ItemStatus.PROCESSING,
                            workerSlot = slot,
                            stageLabel = "Reading…",
                            errorMessage = null
                        )
                        onItemUpdated(started)

                        val startMs = System.currentTimeMillis()
                        val rawBytes = context.contentResolver.openInputStream(item.sourceUri)?.use { it.readBytes() }
                            ?: throw IllegalStateException("Could not open target image")

                        val originalFormat = MetadataEngine.detectFormat(rawBytes)
                        val injectableBytes: ByteArray
                        val convertedMethod: String?
                        if (originalFormat == ImageFormat.OTHER) {
                            onItemUpdated(started.copy(stageLabel = "Converting…"))
                            val preferPng = selectedBlocks.any {
                                it.category == com.cleanmeta.app.metadata.MetadataCategory.C2PA_JUMBF ||
                                    it.category == com.cleanmeta.app.metadata.MetadataCategory.TEXT_CHUNK ||
                                    it.category == com.cleanmeta.app.metadata.MetadataCategory.RESOLUTION_BITS
                            } || item.fileName.endsWith(".png", true)
                            val reencoded = reencodeCleanBitmap(rawBytes, orientation = 1, preferPng = preferPng)
                                ?: throw IllegalStateException("Unsupported or unreadable target image")
                            injectableBytes = reencoded.bytes
                            convertedMethod = "Converted to ${reencoded.format.displayName} + Copied"
                        } else {
                            injectableBytes = rawBytes
                            convertedMethod = null
                        }

                        onItemUpdated(started.copy(stageLabel = "Copying…"))
                        val copyOutcome = MetadataCopier.copy(
                            targetInput = injectableBytes,
                            selectedBlocks = selectedBlocks,
                            clearTargetFirst = config.clearTargetFirst && convertedMethod == null
                        )

                        val sameFormat = originalFormat == copyOutcome.targetFormat && originalFormat != ImageFormat.OTHER
                        val savedUri: Uri
                        val didModifyInPlace: Boolean
                        val locationLabel: String

                        if (config.modifyOriginal && sameFormat) {
                            onItemUpdated(started.copy(stageLabel = "Overwriting…"))
                            if (overwriteOriginalUri(item.sourceUri, copyOutcome.outputBytes)) {
                                savedUri = item.sourceUri
                                didModifyInPlace = true
                                locationLabel = "Overwritten in same folder"
                            } else {
                                onItemUpdated(started.copy(stageLabel = "Saving copy…"))
                                val name = FormatUtils.buildMetaCopyFileName(item.fileName, copyOutcome.targetFormat.extension)
                                savedUri = saveCleanedImage(copyOutcome.outputBytes, name, copyOutcome.targetFormat.mimeType)
                                didModifyInPlace = false
                                locationLabel = "Saved copy in Pictures/RemMeta (original read-only)"
                            }
                        } else {
                            onItemUpdated(started.copy(stageLabel = "Saving…"))
                            val name = FormatUtils.buildMetaCopyFileName(item.fileName, copyOutcome.targetFormat.extension)
                            savedUri = saveCleanedImage(copyOutcome.outputBytes, name, copyOutcome.targetFormat.mimeType)
                            didModifyInPlace = false
                            locationLabel = if (config.modifyOriginal && !sameFormat) {
                                "Saved .${copyOutcome.targetFormat.extension} copy (format changed)"
                            } else {
                                "Saved in Pictures/RemMeta"
                            }
                        }

                        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                        onItemUpdated(
                            item.copy(
                                status = ItemStatus.DONE,
                                workerSlot = 0,
                                stageLabel = if (didModifyInPlace) "Updated ✓" else "Copied ✓",
                                format = copyOutcome.targetFormat,
                                originalSizeBytes = rawBytes.size.toLong(),
                                outputUri = savedUri,
                                outputSizeBytes = copyOutcome.outputBytes.size.toLong(),
                                copiedCount = copyOutcome.copiedBlocks.size,
                                skippedCount = copyOutcome.skippedBlocks.size,
                                skippedReasons = copyOutcome.skippedBlocks.map { "${it.first.marker}: ${it.second}" },
                                resultingFindings = copyOutcome.resultingFindings,
                                modifiedInPlace = didModifyInPlace,
                                savedLocationLabel = locationLabel,
                                methodLabel = convertedMethod ?: "Lossless Binary Copy",
                                elapsedMs = elapsed,
                                errorMessage = null
                            )
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        onItemUpdated(item.copy(status = ItemStatus.QUEUED, workerSlot = 0, stageLabel = "Cancelled"))
                        throw e
                    } catch (e: Exception) {
                        onItemUpdated(
                            item.copy(
                                status = ItemStatus.ERROR,
                                workerSlot = 0,
                                stageLabel = "Failed",
                                errorMessage = e.message ?: "Unexpected error"
                            )
                        )
                    } finally {
                        releaseSlot(slot)
                    }
                }
            }
        }.awaitAll()
    }

    /**
     * Scans queued images (up to 5 in parallel) right after selection so users can tap VIEW META
     * and inspect exactly what metadata exists and what will be removed before cleaning.
     */
    suspend fun inspectBatch(
        items: List<ImageQueueItem>,
        mode: CleanMode,
        onItemUpdated: (ImageQueueItem) -> Unit
    ) = coroutineScope {
        val semaphore = Semaphore(permits = BatchConfig.PARALLEL_WORKERS)
        items.map { item ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    try {
                        onItemUpdated(item.copy(isScanning = true, stageLabel = "Scanning…"))
                        val rawBytes = context.contentResolver.openInputStream(item.sourceUri)?.use { it.readBytes() }
                            ?: return@withPermit onItemUpdated(item.copy(isScanning = false, stageLabel = "Queued"))
                        val outcome = MetadataEngine.inspect(rawBytes, CleanMode.DEEP_CLEAN)
                        val updatedFindings = MetadataEngine.reclassifyForMode(outcome.findings, mode, item.keptBlockKeys)
                        val updated = item.copy(
                            isScanning = false,
                            hasBeenScanned = true,
                            format = outcome.format,
                            originalSizeBytes = rawBytes.size.toLong(),
                            findings = updatedFindings,
                            methodLabel = outcome.methodLabel,
                            stageLabel = if (updatedFindings.any { it.removed }) "Ready" else "Clean"
                        )
                        onItemUpdated(updated)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        onItemUpdated(item.copy(isScanning = false, stageLabel = "Queued"))
                    }
                }
            }
        }.awaitAll()
    }

    /**
     * Processes any number of queued images with strict bounded parallelism (5 images at a time).
     * Assigns each running item a visible worker slot (1..5) and reports real-time progress.
     */
    suspend fun processBatch(
        items: List<ImageQueueItem>,
        config: BatchConfig,
        onWorkerSlotsChanged: (Set<Int>) -> Unit,
        onItemUpdated: (ImageQueueItem) -> Unit
    ) = coroutineScope {
        val maxWorkers = config.parallelism.coerceIn(1, 5)
        val semaphore = Semaphore(permits = maxWorkers)
        val slotMutex = Mutex()
        val activeSlots = linkedSetOf<Int>()

        suspend fun acquireSlot(): Int = slotMutex.withLock {
            val slot = (1..maxWorkers).firstOrNull { it !in activeSlots } ?: 1
            activeSlots.add(slot)
            onWorkerSlotsChanged(activeSlots.toSet())
            slot
        }

        suspend fun releaseSlot(slot: Int) = slotMutex.withLock {
            activeSlots.remove(slot)
            onWorkerSlotsChanged(activeSlots.toSet())
        }

        items.map { item ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val slot = acquireSlot()
                    try {
                        val started = item.copy(
                            status = ItemStatus.PROCESSING,
                            workerSlot = slot,
                            isScanning = false,
                            stageLabel = "Scanning…",
                            errorMessage = null
                        )
                        onItemUpdated(started)

                        val finished = processSingle(started, config) { stage ->
                            onItemUpdated(started.copy(stageLabel = stage))
                        }
                        onItemUpdated(finished)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        onItemUpdated(
                            item.copy(
                                status = ItemStatus.QUEUED,
                                workerSlot = 0,
                                stageLabel = "Cancelled"
                            )
                        )
                        throw e
                    } catch (e: Exception) {
                        onItemUpdated(
                            item.copy(
                                status = ItemStatus.ERROR,
                                workerSlot = 0,
                                stageLabel = "Failed",
                                errorMessage = e.message ?: "Unexpected error"
                            )
                        )
                    } finally {
                        releaseSlot(slot)
                    }
                }
            }
        }.awaitAll()
    }

    private suspend fun processSingle(
        item: ImageQueueItem,
        config: BatchConfig,
        onStage: (String) -> Unit
    ): ImageQueueItem = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()

        val rawBytes = context.contentResolver.openInputStream(item.sourceUri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Could not open image stream")

        onStage("Stripping…")
        var outcome: StripOutcome = MetadataEngine.strip(rawBytes, CleanMode.DEEP_CLEAN, item.keptBlockKeys)

        // Fallback re-encode for unsupported formats (e.g. HEIC, HEIF, AVIF, BMP)
        val finalBytes: ByteArray
        val finalFormat: ImageFormat
        val finalMethod: String
        val finalLossless: Boolean

        if (outcome.format == ImageFormat.OTHER) {
            onStage("Re-encoding…")
            val reencoded = reencodeCleanBitmap(rawBytes, orientation = 1, preferPng = item.fileName.endsWith(".png", true))
                ?: throw IllegalStateException("Unsupported or unreadable image format")
            finalBytes = reencoded.bytes
            finalFormat = reencoded.format
            finalMethod = "Clean Re-encode"
            finalLossless = false
            outcome = MetadataEngine.strip(finalBytes, CleanMode.DEEP_CLEAN).copy(
                originalSizeBytes = rawBytes.size,
                findings = outcome.findings
            )
        } else if (config.autoBakeOrientation && outcome.exifOrientation in 2..8) {
            onStage("Rotating pixels…")
            val baked = reencodeCleanBitmap(
                rawBytes,
                orientation = outcome.exifOrientation,
                preferPng = outcome.format == ImageFormat.PNG
            )
            if (baked != null) {
                // Ensure the re-encoded image itself also passes our binary metadata stripper
                val strippedAgain = MetadataEngine.strip(baked.bytes, CleanMode.DEEP_CLEAN, item.keptBlockKeys)
                finalBytes = strippedAgain.cleanedBytes
                finalFormat = strippedAgain.format
                finalMethod = "Orientation-Baked + Stripped"
                finalLossless = false
                outcome = outcome.copy(
                    cleanedBytes = finalBytes,
                    cleanedSizeBytes = finalBytes.size,
                    remainingFindings = strippedAgain.remainingFindings,
                    lossless = false,
                    methodLabel = finalMethod
                )
            } else {
                finalBytes = outcome.cleanedBytes
                finalFormat = outcome.format
                finalMethod = outcome.methodLabel
                finalLossless = outcome.lossless
            }
        } else {
            finalBytes = outcome.cleanedBytes
            finalFormat = outcome.format
            finalMethod = outcome.methodLabel
            finalLossless = outcome.lossless
        }

        val originalFormat = MetadataEngine.detectFormat(rawBytes)
        val sameFormat = originalFormat == finalFormat && originalFormat != ImageFormat.OTHER

        val savedUri: Uri
        val didModifyInPlace: Boolean
        val locationLabel: String

        if (config.modifyOriginal && sameFormat) {
            onStage("Overwriting…")
            if (overwriteOriginalUri(item.sourceUri, finalBytes)) {
                savedUri = item.sourceUri
                didModifyInPlace = true
                locationLabel = "Overwritten in same folder"
            } else {
                // Provider rejected write (e.g. read-only cloud URI): preserve result as a clean copy
                onStage("Saving copy…")
                val cleanName = FormatUtils.buildCleanFileName(item.fileName, finalFormat.extension)
                savedUri = saveCleanedImage(finalBytes, cleanName, finalFormat.mimeType)
                didModifyInPlace = false
                locationLabel = "Saved copy in Pictures/RemMeta (original read-only)"
            }
        } else if (config.modifyOriginal && !sameFormat) {
            onStage("Saving copy…")
            val cleanName = FormatUtils.buildCleanFileName(item.fileName, finalFormat.extension)
            savedUri = saveCleanedImage(finalBytes, cleanName, finalFormat.mimeType)
            didModifyInPlace = false
            locationLabel = "Saved .${finalFormat.extension} copy (format changed)"
        } else {
            onStage("Saving…")
            val cleanName = FormatUtils.buildCleanFileName(item.fileName, finalFormat.extension)
            savedUri = saveCleanedImage(finalBytes, cleanName, finalFormat.mimeType)
            didModifyInPlace = false
            locationLabel = "Saved in Pictures/RemMeta"
        }

        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        val originalSize = rawBytes.size.toLong()
        val cleanedSize = finalBytes.size.toLong()

        item.copy(
            status = ItemStatus.DONE,
            workerSlot = 0,
            isScanning = false,
            hasBeenScanned = true,
            stageLabel = when {
                didModifyInPlace && outcome.isVerifiedClean -> "Overwritten ✓"
                didModifyInPlace -> "Overwritten"
                outcome.isVerifiedClean -> "Verified Clean"
                else -> "Cleaned"
            },
            format = finalFormat,
            originalSizeBytes = originalSize,
            cleanedUri = savedUri,
            cleanedSizeBytes = cleanedSize,
            bytesRemoved = (originalSize - cleanedSize).coerceAtLeast(0L),
            methodLabel = if (finalLossless) "Lossless Binary" else finalMethod,
            elapsedMs = elapsed,
            verifiedClean = outcome.isVerifiedClean,
            findings = outcome.findings,
            remainingFindings = outcome.remainingFindings,
            modifiedInPlace = didModifyInPlace,
            savedLocationLabel = locationLabel,
            errorMessage = null
        )
    }

    /**
     * Safely overwrites the original document/media URI in-place with strict truncation ("wt" / "rwt")
     * so no leftover trailing metadata bytes can survive at the end of a shorter cleaned file.
     * Never called unless cleanedBytes is already computed and validated in memory.
     */
    private fun overwriteOriginalUri(uri: Uri, cleanedBytes: ByteArray): Boolean {
        if (cleanedBytes.isEmpty()) return false
        // Primary: "wt" (write + truncate) works on SAF DocumentProviders and writable MediaStore URIs
        try {
            val stream = context.contentResolver.openOutputStream(uri, "wt")
            if (stream != null) {
                stream.use {
                    it.write(cleanedBytes)
                    it.flush()
                }
                return true
            }
        } catch (_: Exception) {
            // Fall through to descriptor-based rwt + explicit channel truncate
        }

        // Secondary: ParcelFileDescriptor with "rwt" + explicit FileChannel.truncate(0)
        return try {
            context.contentResolver.openFileDescriptor(uri, "rwt")?.use { pfd ->
                FileOutputStream(pfd.fileDescriptor).use { out ->
                    out.channel.truncate(0L)
                    out.write(cleanedBytes)
                    out.flush()
                }
                true
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private data class ReencodeResult(val bytes: ByteArray, val format: ImageFormat)

    private fun reencodeCleanBitmap(
        rawBytes: ByteArray,
        orientation: Int,
        preferPng: Boolean
    ): ReencodeResult? {
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
        val matrix = Matrix().apply {
            when (orientation) {
                2 -> postScale(-1f, 1f)
                3 -> postRotate(180f)
                4 -> {
                    postRotate(180f)
                    postScale(-1f, 1f)
                }
                5 -> {
                    postRotate(90f)
                    postScale(-1f, 1f)
                }
                6 -> postRotate(90f)
                7 -> {
                    postRotate(270f)
                    postScale(-1f, 1f)
                }
                8 -> postRotate(270f)
            }
        }
        val outputBitmap = if (orientation in 2..8) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val out = ByteArrayOutputStream()
        val targetFormat = if (preferPng) ImageFormat.PNG else ImageFormat.JPEG
        val compressFormat = if (preferPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val quality = if (preferPng) 100 else 95
        outputBitmap.compress(compressFormat, quality, out)
        outputBitmap.recycle()
        return ReencodeResult(out.toByteArray(), targetFormat)
    }

    private fun saveCleanedImage(bytes: ByteArray, fileName: String, mimeType: String): Uri {
        // Primary: Scoped MediaStore save to Pictures/RemMeta/ (no runtime permission needed on API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/RemMeta")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                try {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("Failed to write MediaStore stream")
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    return uri
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            }
        } else {
            try {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "RemMeta"
                )
                if (!dir.exists()) dir.mkdirs()
                val outFile = uniqueFile(dir, fileName)
                FileOutputStream(outFile).use { it.write(bytes) }
                return FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    outFile
                )
            } catch (_: Exception) {
                // Fall through to app cache folder if legacy external permission was denied
            }
        }

        // Safe fallback: internal cache directory exposed via FileProvider
        val cacheDir = File(context.cacheDir, "cleaned")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val cacheFile = uniqueFile(cacheDir, fileName)
        FileOutputStream(cacheFile).use { it.write(bytes) }
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            cacheFile
        )
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "${stem}_$index$ext")
            index++
        }
        return candidate
    }
}
