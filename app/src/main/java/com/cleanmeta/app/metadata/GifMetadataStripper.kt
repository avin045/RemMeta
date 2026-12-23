package com.cleanmeta.app.metadata

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Lossless binary GIF metadata stripper.
 * Removes Comment Extensions (0xFE) and XMP/C2PA/metadata Application Extensions (0xFF),
 * while preserving NETSCAPE2.0 / ANIMEXTS1.0 animation loops and dropping trailing bytes after 0x3B.
 */
object GifMetadataStripper {

    fun isGif(bytes: ByteArray): Boolean {
        if (bytes.size < 6) return false
        val header = String(bytes, 0, 6, StandardCharsets.US_ASCII)
        return header == "GIF87a" || header == "GIF89a"
    }

    fun strip(input: ByteArray, keptBlockKeys: Set<String> = emptySet()): StripOutcome {
        if (input.size < 14) {
            return StripOutcome(
                format = ImageFormat.GIF,
                cleanedBytes = input,
                originalSizeBytes = input.size,
                cleanedSizeBytes = input.size,
                findings = emptyList(),
                remainingFindings = emptyList(),
                lossless = true
            )
        }

        val findings = mutableListOf<MetadataFinding>()
        val out = ByteArrayOutputStream(input.size)
        var findingIdx = 0

        fun nextKey(tag: String): String = "GIF:${findingIdx++}:$tag"

        // Header (6) + Logical Screen Descriptor (7)
        val packed = input[10].toInt() and 0xFF
        val hasGct = (packed and 0x80) != 0
        val gctSize = if (hasGct) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        val headerEnd = 13 + gctSize
        if (headerEnd > input.size) {
            return StripOutcome(
                format = ImageFormat.GIF,
                cleanedBytes = input,
                originalSizeBytes = input.size,
                cleanedSizeBytes = input.size,
                findings = emptyList(),
                remainingFindings = emptyList(),
                lossless = true
            )
        }
        out.write(input, 0, headerEnd)

        var pos = headerEnd
        var reachedTrailer = false

        fun skipSubBlocks(start: Int): Int {
            var p = start
            while (p < input.size) {
                val blockSize = input[p].toInt() and 0xFF
                p++
                if (blockSize == 0) return p
                p += blockSize
            }
            return input.size
        }

        while (pos < input.size) {
            val introducer = input[pos].toInt() and 0xFF
            when (introducer) {
                0x3B -> { // Trailer
                    out.write(0x3B)
                    pos++
                    reachedTrailer = true
                    break
                }
                0x2C -> { // Image Descriptor
                    if (pos + 10 > input.size) break
                    val imgStart = pos
                    val imgPacked = input[pos + 9].toInt() and 0xFF
                    val hasLct = (imgPacked and 0x80) != 0
                    val lctSize = if (hasLct) 3 * (1 shl ((imgPacked and 0x07) + 1)) else 0
                    pos += 10 + lctSize
                    if (pos >= input.size) break
                    pos++ // LZW min code size
                    pos = skipSubBlocks(pos)
                    out.write(input, imgStart, minOf(pos, input.size) - imgStart)
                }
                0x21 -> { // Extension
                    if (pos + 2 > input.size) break
                    val extStart = pos
                    val label = input[pos + 1].toInt() and 0xFF
                    pos += 2
                    when (label) {
                        0xFE -> { // Comment extension
                            val key = nextKey("COM")
                            val remove = key !in keptBlockKeys
                            pos = skipSubBlocks(pos)
                            val size = pos - extStart
                            findings.add(
                                MetadataFinding(
                                    category = MetadataCategory.COMMENT,
                                    marker = "GIF Comment",
                                    sizeBytes = size,
                                    fields = listOf("Comment Block" to "$size bytes"),
                                    removed = remove,
                                    blockKey = key
                                )
                            )
                            if (!remove) {
                                out.write(input, extStart, minOf(pos, input.size) - extStart)
                            }
                        }
                        0xFF -> { // Application extension
                            if (pos >= input.size) break
                            val appBlockLen = input[pos].toInt() and 0xFF
                            val appId = if (pos + 1 + appBlockLen <= input.size) {
                                String(input, pos + 1, appBlockLen, StandardCharsets.US_ASCII)
                            } else ""
                            pos += 1 + appBlockLen
                            pos = skipSubBlocks(pos)
                            val size = pos - extStart
                            val keepApp = appId.startsWith("NETSCAPE") || appId.startsWith("ANIMEXTS")
                            if (keepApp) {
                                out.write(input, extStart, minOf(pos, input.size) - extStart)
                            } else {
                                val key = nextKey("APP")
                                val remove = key !in keptBlockKeys
                                val cat = when {
                                    appId.contains("XMP", ignoreCase = true) -> MetadataCategory.XMP
                                    appId.contains("C2PA", ignoreCase = true) || appId.contains("JUMB", ignoreCase = true) -> MetadataCategory.C2PA_JUMBF
                                    else -> MetadataCategory.OTHER_ANCILLARY
                                }
                                findings.add(
                                    MetadataFinding(
                                        category = cat,
                                        marker = "GIF AppExt ($appId)",
                                        sizeBytes = size,
                                        fields = listOf("Application Extension" to "$appId ($size bytes)"),
                                        removed = remove,
                                        blockKey = key
                                    )
                                )
                                if (!remove) {
                                    out.write(input, extStart, minOf(pos, input.size) - extStart)
                                }
                            }
                        }
                        else -> { // Graphic Control (0xF9), Plain Text (0x01) — preserve
                            pos = skipSubBlocks(pos)
                            out.write(input, extStart, minOf(pos, input.size) - extStart)
                        }
                    }
                }
                else -> {
                    out.write(input, pos, input.size - pos)
                    pos = input.size
                    break
                }
            }
        }

        if (reachedTrailer && pos < input.size) {
            val key = "GIF:trailing"
            val remove = key !in keptBlockKeys
            val trailing = input.size - pos
            findings.add(
                MetadataFinding(
                    category = MetadataCategory.TRAILING_DATA,
                    marker = "Trailing Data after GIF Trailer",
                    sizeBytes = trailing,
                    fields = listOf("Hidden Bytes" to "$trailing bytes after 0x3B"),
                    removed = remove,
                    blockKey = key
                )
            )
            if (!remove) {
                out.write(input, pos, trailing)
            }
        }

        val cleaned = out.toByteArray()
        return StripOutcome(
            format = ImageFormat.GIF,
            cleanedBytes = cleaned,
            originalSizeBytes = input.size,
            cleanedSizeBytes = cleaned.size,
            findings = findings,
            remainingFindings = emptyList(),
            lossless = true,
            methodLabel = "Lossless Binary"
        )
    }
}
