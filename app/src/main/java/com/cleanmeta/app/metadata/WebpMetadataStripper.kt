package com.cleanmeta.app.metadata

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Lossless binary RIFF/WebP metadata stripper.
 * Strips EXIF, XMP, C2PA, JUMB (and ICCP in DEEP_CLEAN mode), updates VP8X flags & RIFF size,
 * and drops trailing bytes after the RIFF container payload.
 */
object WebpMetadataStripper {

    private val RIFF_MAGIC = "RIFF".toByteArray(Charsets.US_ASCII)
    private val WEBP_MAGIC = "WEBP".toByteArray(Charsets.US_ASCII)

    private const val VP8X_FLAG_ICCP = 0x20
    private const val VP8X_FLAG_EXIF = 0x08
    private const val VP8X_FLAG_XMP = 0x04

    fun isWebp(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            BinaryHelpers.startsWith(bytes, RIFF_MAGIC, 0) &&
            BinaryHelpers.startsWith(bytes, WEBP_MAGIC, 8)

    fun strip(input: ByteArray, mode: CleanMode, keptBlockKeys: Set<String> = emptySet()): StripOutcome {
        val findings = mutableListOf<MetadataFinding>()
        val riffSize = BinaryHelpers.u32LE(input, 4)
        val logicalEnd = minOf(input.size.toLong(), riffSize + 8L).toInt()
        val body = ByteArrayOutputStream(input.size)
        body.write(WEBP_MAGIC)

        var exifOrientation = 1
        var findingIdx = 0
        var vp8xFlagOffsetInBody = -1
        var keptExif = false
        var keptXmp = false
        var keptIccp = false
        var pos = 12

        fun nextKey(tag: String): String = "WEBP:${findingIdx++}:$tag"

        while (pos + 8 <= logicalEnd) {
            val fourCC = String(input, pos, 4, StandardCharsets.US_ASCII)
            val chunkSizeLong = BinaryHelpers.u32LE(input, pos + 4)
            if (chunkSizeLong < 0 || pos + 8L + chunkSizeLong > input.size.toLong()) {
                return StripOutcome(
                    format = ImageFormat.WEBP,
                    cleanedBytes = input,
                    originalSizeBytes = input.size,
                    cleanedSizeBytes = input.size,
                    findings = findings,
                    remainingFindings = findings,
                    lossless = true,
                    methodLabel = "Skipped (invalid chunk)"
                )
            }
            val chunkSize = chunkSizeLong.toInt()
            val paddedSize = chunkSize + (chunkSize and 1)
            val chunkTotal = 8 + paddedSize
            val payload = input.copyOfRange(pos + 8, pos + 8 + chunkSize)

            when (fourCC) {
                "EXIF" -> {
                    val key = nextKey("EXIF")
                    val remove = key !in keptBlockKeys
                    val exifOffset = if (BinaryHelpers.startsWith(payload, "Exif\u0000\u0000".toByteArray())) 6 else 0
                    val parsed = BinaryHelpers.parseExifTiff(payload, exifOffset)
                    if (parsed.orientation in 1..8) exifOrientation = parsed.orientation
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.EXIF,
                            marker = "WEBP EXIF",
                            sizeBytes = chunkTotal,
                            fields = parsed.fields.ifEmpty { listOf("EXIF Block" to "$chunkSize bytes") },
                            removed = remove,
                            blockKey = key
                        )
                    )
                    if (!remove) {
                        keptExif = true
                        body.write(input, pos, minOf(chunkTotal, input.size - pos))
                    }
                }
                "XMP " -> {
                    val key = nextKey("XMP")
                    val remove = key !in keptBlockKeys
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.XMP,
                            marker = "WEBP XMP",
                            sizeBytes = chunkTotal,
                            fields = listOf("XMP Packet" to "$chunkSize bytes"),
                            removed = remove,
                            blockKey = key
                        )
                    )
                    if (!remove) {
                        keptXmp = true
                        body.write(input, pos, minOf(chunkTotal, input.size - pos))
                    }
                }
                "C2PA", "c2pa", "JUMB", "jumb" -> {
                    val key = nextKey(fourCC)
                    val remove = key !in keptBlockKeys
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.C2PA_JUMBF,
                            marker = "WEBP $fourCC (C2PA / JUMBF)",
                            sizeBytes = chunkTotal,
                            fields = BinaryHelpers.parseC2paFields(payload),
                            removed = remove,
                            blockKey = key
                        )
                    )
                    if (!remove) {
                        body.write(input, pos, minOf(chunkTotal, input.size - pos))
                    }
                }
                "ICCP" -> {
                    val key = nextKey("ICCP")
                    val defaultRemove = mode == CleanMode.DEEP_CLEAN
                    val remove = defaultRemove && key !in keptBlockKeys
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.ICC_PROFILE,
                            marker = "WEBP ICCP",
                            sizeBytes = chunkTotal,
                            fields = BinaryHelpers.parseIccFields(payload).ifEmpty { listOf("ICC Profile" to "$chunkSize bytes") },
                            removed = remove,
                            blockKey = key
                        )
                    )
                    if (!remove) {
                        keptIccp = true
                        body.write(input, pos, minOf(chunkTotal, input.size - pos))
                    }
                }
                "VP8X" -> {
                    val vp8x = input.copyOfRange(pos, minOf(pos + chunkTotal, input.size))
                    if (vp8x.size >= 9) {
                        vp8xFlagOffsetInBody = body.size() + 8
                    }
                    body.write(vp8x)
                }
                else -> {
                    body.write(input, pos, minOf(chunkTotal, input.size - pos))
                }
            }
            pos += chunkTotal
        }

        val bodyBytes = body.toByteArray()
        if (vp8xFlagOffsetInBody in bodyBytes.indices) {
            var flags = bodyBytes[vp8xFlagOffsetInBody].toInt() and 0xFF
            flags = flags and (VP8X_FLAG_EXIF or VP8X_FLAG_XMP or VP8X_FLAG_ICCP).inv()
            if (keptExif) flags = flags or VP8X_FLAG_EXIF
            if (keptXmp) flags = flags or VP8X_FLAG_XMP
            if (keptIccp) flags = flags or VP8X_FLAG_ICCP
            bodyBytes[vp8xFlagOffsetInBody] = flags.toByte()
        }

        val trailingOut = ByteArrayOutputStream()
        if (logicalEnd < input.size) {
            val key = "WEBP:trailing"
            val remove = key !in keptBlockKeys
            val trailingBytes = input.size - logicalEnd
            findings.add(
                MetadataFinding(
                    category = MetadataCategory.TRAILING_DATA,
                    marker = "Trailing Data after RIFF",
                    sizeBytes = trailingBytes,
                    fields = listOf("Hidden Bytes" to "$trailingBytes bytes after WEBP"),
                    removed = remove,
                    blockKey = key
                )
            )
            if (!remove) {
                trailingOut.write(input, logicalEnd, trailingBytes)
            }
        }

        val finalOut = ByteArrayOutputStream(bodyBytes.size + 8 + trailingOut.size())
        finalOut.write(RIFF_MAGIC)
        BinaryHelpers.writeU32LE(finalOut, bodyBytes.size.toLong())
        finalOut.write(bodyBytes)
        if (trailingOut.size() > 0) {
            finalOut.write(trailingOut.toByteArray())
        }

        val cleaned = finalOut.toByteArray()
        return StripOutcome(
            format = ImageFormat.WEBP,
            cleanedBytes = cleaned,
            originalSizeBytes = input.size,
            cleanedSizeBytes = cleaned.size,
            findings = findings,
            remainingFindings = emptyList(),
            exifOrientation = if (keptExif) 1 else exifOrientation,
            lossless = true,
            methodLabel = "Lossless Binary"
        )
    }
}
