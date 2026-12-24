package com.cleanmeta.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import java.util.Locale

object FormatUtils {

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }

    fun getFileNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "image_${System.currentTimeMillis()}"
        var size = 0L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        return name to size
    }

    fun buildCleanFileName(originalName: String, extension: String): String {
        val base = originalName.substringAfterLast('/').substringAfterLast('\\')
        val stem = base.substringBeforeLast('.', base)
            .replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .trim()
            .ifEmpty { "image" }
        val cleanStem = if (stem.endsWith("_clean")) stem else "${stem}_clean"
        return "$cleanStem.$extension"
    }

    fun buildMetaCopyFileName(originalName: String, extension: String): String {
        val base = originalName.substringAfterLast('/').substringAfterLast('\\')
        val stem = base.substringBeforeLast('.', base)
            .replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .trim()
            .ifEmpty { "image" }
        val outStem = if (stem.endsWith("_meta")) stem else "${stem}_meta"
        return "$outStem.$extension"
    }

    fun loadThumbnail(context: Context, uri: Uri, targetPx: Int = 160): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (_: Exception) {
            null
        }
    }
}
