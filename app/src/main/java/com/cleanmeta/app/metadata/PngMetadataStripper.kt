package com.cleanmeta.app.metadata

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Lossless binary PNG chunk stripper.
 * Removes caBX (C2PA/JUMBF as seen in ChatGPT.png), zTXt (Raw profile type APP1 with Picasa/EXIF/
 * ImageUniqueID/Thumbnail as seen in gemini.png), tEXt, iTXt, eXIf, tIME, pHYs, sBIT, trailing data
 * after IEND, and optionally color profile chunks (iCCP/sRGB/gAMA/cHRM) in DEEP_CLEAN mode.
 */
object PngMetadataStripper {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    private val CRITICAL_AND_ALPHA = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS")
    private val COLOR_PROFILE_CHUNKS = setOf("iCCP", "sRGB", "gAMA", "cHRM")
    private val ANIMATION_CHUNKS = setOf("acTL", "fcTL", "fdAT")

    fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= 8 && BinaryHelpers.startsWith(bytes, PNG_SIGNATURE)

    fun strip(input: ByteArray, mode: CleanMode, keptBlockKeys: Set<String> = emptySet()): StripOutcome {
        val findings = mutableListOf<MetadataFinding>()
        val out = ByteArrayOutputStream(input.size)
        out.write(PNG_SIGNATURE)

        var pos = 8
        var reachedIend = false
        var exifOrientation = 1
        var exifKept = false
        var findingIdx = 0

        fun nextKey(tag: String): String = "PNG:${findingIdx++}:$tag"

        while (pos + 12 <= input.size) {
            val lengthLong = BinaryHelpers.u32BE(input, pos)
            if (lengthLong < 0 || lengthLong > (input.size - pos - 12).toLong()) {
                // Corrupt chunk boundary: bail safely with original bytes
                return StripOutcome(
                    format = ImageFormat.PNG,
                    cleanedBytes = input,
                    originalSizeBytes = input.size,
                    cleanedSizeBytes = input.size,
                    findings = findings,
                    remainingFindings = findings,
                    lossless = true,
                    methodLabel = "Skipped (invalid chunk)"
                )
            }
            val length = lengthLong.toInt()
            val typeBytes = input.copyOfRange(pos + 4, pos + 8)
            val chunkType = String(typeBytes, StandardCharsets.US_ASCII)
            val dataStart = pos + 8
            val dataEnd = dataStart + length
            val chunkTotalSize = length + 12
            val data = input.copyOfRange(dataStart, dataEnd)

            val shouldKeep = when {
                chunkType in CRITICAL_AND_ALPHA || chunkType in ANIMATION_CHUNKS -> true
                chunkType in COLOR_PROFILE_CHUNKS -> {
                    val key = nextKey(chunkType)
                    val defaultRemove = mode == CleanMode.DEEP_CLEAN
                    val remove = defaultRemove && key !in keptBlockKeys
                    if (chunkType == "iCCP") {
                        findings.add(
                            MetadataFinding(
                                category = MetadataCategory.ICC_PROFILE,
                                marker = "PNG iCCP (ICC Profile)",
                                sizeBytes = chunkTotalSize,
                                fields = parseIccpFields(data),
                                removed = remove,
                                blockKey = key
                            )
                        )
                    } else if (defaultRemove) {
                        findings.add(
                            MetadataFinding(
                                category = MetadataCategory.ICC_PROFILE,
                                marker = "PNG $chunkType",
                                sizeBytes = chunkTotalSize,
                                fields = listOf(chunkType to "$length bytes"),
                                removed = remove,
                                blockKey = key
                            )
                        )
                    }
                    !remove
                }
                else -> {
                    val key = nextKey(chunkType)
                    val remove = key !in keptBlockKeys
                    val finding = classifyRemovedChunk(chunkType, data, chunkTotalSize)
                    if (finding.exifOrientation in 1..8) {
                        exifOrientation = finding.exifOrientation
                        if (!remove && chunkType == "eXIf") exifKept = true
                    }
                    findings.add(finding.metadata.copy(removed = remove, blockKey = key))
                    !remove
                }
            }

            if (shouldKeep) {
                out.write(input, pos, chunkTotalSize)
            }

            pos += chunkTotalSize
            if (chunkType == "IEND") {
                reachedIend = true
                break
            }
        }

        // Hidden trailing bytes after IEND chunk
        if (reachedIend && pos < input.size) {
            val key = "PNG:trailing"
            val remove = key !in keptBlockKeys
            val trailingBytes = input.size - pos
            val slice = input.copyOfRange(pos, minOf(input.size, pos + 4096))
            val isC2pa = BinaryHelpers.containsAscii(slice, "c2pa") ||
                BinaryHelpers.containsAscii(slice, "jumb")
            findings.add(
                MetadataFinding(
                    category = MetadataCategory.TRAILING_DATA,
                    marker = if (isC2pa) "Trailing Data (C2PA / JUMBF)" else "Trailing Data after IEND",
                    sizeBytes = trailingBytes,
                    fields = listOf("Hidden Bytes" to "$trailingBytes bytes after IEND"),
                    removed = remove,
                    blockKey = key
                )
            )
            if (!remove) {
                out.write(input, pos, trailingBytes)
            }
        }

        val cleaned = out.toByteArray()
        return StripOutcome(
            format = ImageFormat.PNG,
            cleanedBytes = cleaned,
            originalSizeBytes = input.size,
            cleanedSizeBytes = cleaned.size,
            findings = findings,
            remainingFindings = emptyList(),
            exifOrientation = if (exifKept) 1 else exifOrientation,
            lossless = true,
            methodLabel = "Lossless Binary"
        )
    }

    private data class ChunkClassification(
        val metadata: MetadataFinding,
        val exifOrientation: Int = 1
    )

    private fun classifyRemovedChunk(chunkType: String, data: ByteArray, totalSize: Int): ChunkClassification {
        return when (chunkType) {
            "caBX", "jUMb" -> ChunkClassification(
                MetadataFinding(
                    category = MetadataCategory.C2PA_JUMBF,
                    marker = "PNG $chunkType (C2PA / JUMBF)",
                    sizeBytes = totalSize,
                    fields = BinaryHelpers.parseC2paFields(data),
                    removed = true
                )
            )
            "eXIf" -> {
                val parsed = BinaryHelpers.parseExifTiff(data, 0)
                ChunkClassification(
                    metadata = MetadataFinding(
                        category = MetadataCategory.EXIF,
                        marker = "PNG eXIf",
                        sizeBytes = totalSize,
                        fields = parsed.fields.ifEmpty { listOf("EXIF Block" to "${data.size} bytes") },
                        removed = true
                    ),
                    exifOrientation = parsed.orientation
                )
            }
            "zTXt" -> parseZtxtChunk(data, totalSize)
            "tEXt" -> parseTextChunk(data, totalSize)
            "iTXt" -> parseItxtChunk(data, totalSize)
            "tIME" -> {
                val timeStr = if (data.size >= 7) {
                    val y = BinaryHelpers.u16BE(data, 0)
                    val mo = BinaryHelpers.u8(data, 2)
                    val d = BinaryHelpers.u8(data, 3)
                    val h = BinaryHelpers.u8(data, 4)
                    val mi = BinaryHelpers.u8(data, 5)
                    val s = BinaryHelpers.u8(data, 6)
                    "%04d-%02d-%02d %02d:%02d:%02d".format(y, mo, d, h, mi, s)
                } else "${data.size} bytes"
                ChunkClassification(
                    MetadataFinding(
                        category = MetadataCategory.TEXT_CHUNK,
                        marker = "PNG tIME",
                        sizeBytes = totalSize,
                        fields = listOf("ModifyDate" to timeStr),
                        removed = true
                    )
                )
            }
            "sBIT" -> ChunkClassification(
                MetadataFinding(
                    category = MetadataCategory.RESOLUTION_BITS,
                    marker = "PNG sBIT",
                    sizeBytes = totalSize,
                    fields = listOf("SignificantBits" to data.joinToString(" ") { (it.toInt() and 0xFF).toString() }),
                    removed = true
                )
            )
            "pHYs" -> {
                val physFields = if (data.size >= 9) {
                    val ppuX = BinaryHelpers.u32BE(data, 0)
                    val ppuY = BinaryHelpers.u32BE(data, 4)
                    val unit = if (BinaryHelpers.u8(data, 8) == 1) "meters" else "unknown"
                    listOf("PixelsPerUnit" to "${ppuX}x$ppuY ($unit)")
                } else listOf("pHYs" to "${data.size} bytes")
                ChunkClassification(
                    MetadataFinding(
                        category = MetadataCategory.RESOLUTION_BITS,
                        marker = "PNG pHYs",
                        sizeBytes = totalSize,
                        fields = physFields,
                        removed = true
                    )
                )
            }
            else -> {
                val isC2pa = BinaryHelpers.containsAscii(data, "c2pa") ||
                    BinaryHelpers.containsAscii(data, "jumb")
                ChunkClassification(
                    MetadataFinding(
                        category = if (isC2pa) MetadataCategory.C2PA_JUMBF else MetadataCategory.OTHER_ANCILLARY,
                        marker = "PNG $chunkType",
                        sizeBytes = totalSize,
                        fields = if (isC2pa) BinaryHelpers.parseC2paFields(data) else listOf("Chunk Data" to "${data.size} bytes"),
                        removed = true
                    )
                )
            }
        }
    }

    private fun parseZtxtChunk(data: ByteArray, totalSize: Int): ChunkClassification {
        val nul = data.indexOf(0)
        if (nul < 0 || nul + 2 > data.size) {
            return ChunkClassification(
                MetadataFinding(
                    category = MetadataCategory.TEXT_CHUNK,
                    marker = "PNG zTXt",
                    sizeBytes = totalSize,
                    fields = listOf("Compressed Text" to "${data.size} bytes"),
                    removed = true
                )
            )
        }
        val keyword = String(data, 0, nul, StandardCharsets.ISO_8859_1)
        val compressed = data.copyOfRange(nul + 2, data.size)
        val inflated = BinaryHelpers.inflateSafe(compressed)

        if (keyword.contains("APP1", ignoreCase = true) || keyword.contains("exif", ignoreCase = true)) {
            val decoded = inflated?.let { BinaryHelpers.decodeRawHexProfile(String(it, StandardCharsets.ISO_8859_1)) }
            if (decoded != null) {
                val exifPrefixOffset = if (BinaryHelpers.startsWith(decoded, "Exif\u0000\u0000".toByteArray())) 6 else 0
                val parsed = BinaryHelpers.parseExifTiff(decoded, exifPrefixOffset)
                val fields = mutableListOf<Pair<String, String>>()
                fields.add("RawProfile" to keyword)
                fields.addAll(parsed.fields)
                return ChunkClassification(
                    metadata = MetadataFinding(
                        category = MetadataCategory.EXIF,
                        marker = "PNG zTXt ($keyword)",
                        sizeBytes = totalSize,
                        fields = fields,
                        removed = true
                    ),
                    exifOrientation = parsed.orientation
                )
            }
        }

        val valuePreview = inflated?.let {
            String(it, StandardCharsets.UTF_8).replace(Regex("[\\x00-\\x1F]+"), " ").trim().take(64)
        } ?: "${compressed.size} bytes compressed"
        return ChunkClassification(
            MetadataFinding(
                category = MetadataCategory.TEXT_CHUNK,
                marker = "PNG zTXt ($keyword)",
                sizeBytes = totalSize,
                fields = listOf(keyword to valuePreview),
                removed = true
            )
        )
    }

    private fun parseTextChunk(data: ByteArray, totalSize: Int): ChunkClassification {
        val nul = data.indexOf(0)
        if (nul < 0) {
            return ChunkClassification(
                MetadataFinding(
                    category = MetadataCategory.TEXT_CHUNK,
                    marker = "PNG tEXt",
                    sizeBytes = totalSize,
                    fields = listOf("Text" to "${data.size} bytes"),
                    removed = true
                )
            )
        }
        val keyword = String(data, 0, nul, StandardCharsets.ISO_8859_1)
        val value = String(data, nul + 1, data.size - nul - 1, StandardCharsets.ISO_8859_1)
            .replace(Regex("[\\x00-\\x1F]+"), " ").trim()
        return ChunkClassification(
            MetadataFinding(
                category = MetadataCategory.TEXT_CHUNK,
                marker = "PNG tEXt ($keyword)",
                sizeBytes = totalSize,
                fields = listOf(keyword to if (value.length > 64) value.take(61) + "…" else value),
                removed = true
            )
        )
    }

    private fun parseItxtChunk(data: ByteArray, totalSize: Int): ChunkClassification {
        val nul = data.indexOf(0)
        if (nul < 0) {
            return ChunkClassification(
                MetadataFinding(
                    category = MetadataCategory.TEXT_CHUNK,
                    marker = "PNG iTXt",
                    sizeBytes = totalSize,
                    fields = listOf("International Text" to "${data.size} bytes"),
                    removed = true
                )
            )
        }
        val keyword = String(data, 0, nul, StandardCharsets.ISO_8859_1)
        val isXmp = keyword.contains("xmp", ignoreCase = true)
        val isC2pa = keyword.contains("c2pa", ignoreCase = true) ||
            BinaryHelpers.containsAscii(data, "c2pa") ||
            BinaryHelpers.containsAscii(data, "jumb")
        val cat = when {
            isC2pa -> MetadataCategory.C2PA_JUMBF
            isXmp -> MetadataCategory.XMP
            else -> MetadataCategory.TEXT_CHUNK
        }
        return ChunkClassification(
            MetadataFinding(
                category = cat,
                marker = "PNG iTXt ($keyword)",
                sizeBytes = totalSize,
                fields = listOf(keyword to "${data.size} bytes"),
                removed = true
            )
        )
    }

    private fun parseIccpFields(data: ByteArray): List<Pair<String, String>> {
        val nul = data.indexOf(0)
        val name = if (nul > 0) String(data, 0, nul, StandardCharsets.ISO_8859_1) else "ICC Profile"
        val inflated = if (nul >= 0 && nul + 2 < data.size) {
            BinaryHelpers.inflateSafe(data.copyOfRange(nul + 2, data.size))
        } else null
        val fields = mutableListOf<Pair<String, String>>("ProfileName" to name)
        if (inflated != null) fields.addAll(BinaryHelpers.parseIccFields(inflated))
        return fields.distinctBy { it.first }
    }
}
