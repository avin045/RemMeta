package com.cleanmeta.app.metadata

import java.io.ByteArrayOutputStream

/**
 * Lossless binary JPEG metadata stripper.
 * Removes APP11 (C2PA/JUMBF as seen in Claude JPEGs), APP1 (EXIF/XMP), APP13 (IPTC/Photoshop),
 * APP12, COM, vendor APP3-APP15 markers, trailing bytes after EOI, and optionally APP2 (ICC_Profile).
 */
object JpegMetadataStripper {

    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val XMP_EXT_HEADER = "http://ns.adobe.com/xmp/extension/\u0000".toByteArray(Charsets.US_ASCII)
    private val ICC_HEADER = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
    private val PHOTOSHOP_HEADER = "Photoshop 3.0\u0000".toByteArray(Charsets.US_ASCII)

    fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 4 && (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xFF) == 0xD8

    fun strip(input: ByteArray, mode: CleanMode, keptBlockKeys: Set<String> = emptySet()): StripOutcome {
        val findings = mutableListOf<MetadataFinding>()
        val out = ByteArrayOutputStream(input.size)
        var exifOrientation = 1
        var exifKept = false
        var findingIdx = 0

        fun nextKey(tag: String): String = "JPEG:${findingIdx++}:$tag"

        // Write SOI
        out.write(0xFF)
        out.write(0xD8)

        var pos = 2
        var reachedEoi = false

        while (pos < input.size) {
            // Find marker prefix 0xFF
            if ((input[pos].toInt() and 0xFF) != 0xFF) {
                // Unexpected non-marker bytes before SOS: stop safely by returning original if corrupt
                return StripOutcome(
                    format = ImageFormat.JPEG,
                    cleanedBytes = input,
                    originalSizeBytes = input.size,
                    cleanedSizeBytes = input.size,
                    findings = findings,
                    remainingFindings = findings,
                    exifOrientation = exifOrientation,
                    lossless = true,
                    methodLabel = "Skipped (invalid marker)"
                )
            }

            // Skip fill bytes (0xFF 0xFF ...)
            while (pos < input.size && (input[pos].toInt() and 0xFF) == 0xFF) {
                pos++
            }
            if (pos >= input.size) break

            val marker = input[pos].toInt() and 0xFF
            pos++

            // Standalone markers without length
            if (marker == 0xD9) { // EOI
                out.write(0xFF)
                out.write(0xD9)
                reachedEoi = true
                break
            }
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) {
                out.write(0xFF)
                out.write(marker)
                continue
            }

            // SOS (Start of Scan) — copy header + entropy-coded scan until EOI
            if (marker == 0xDA) {
                out.write(0xFF)
                out.write(marker)
                if (pos + 2 > input.size) break
                val sosLen = BinaryHelpers.u16BE(input, pos)
                val scanStart = pos
                val scanEnd = findEoiFromScan(input, scanStart + sosLen)
                if (scanEnd >= 0) {
                    out.write(input, scanStart, scanEnd - scanStart)
                    out.write(0xFF)
                    out.write(0xD9)
                    pos = scanEnd + 2
                    reachedEoi = true
                } else {
                    // No explicit EOI found; keep remaining bytes cleanly
                    out.write(input, scanStart, input.size - scanStart)
                    pos = input.size
                }
                break
            }

            // Markers with 2-byte big-endian length (includes the 2 length bytes)
            if (pos + 2 > input.size) break
            val segLen = BinaryHelpers.u16BE(input, pos)
            if (segLen < 2 || pos + segLen > input.size) break

            val payloadStart = pos + 2
            val payloadLen = segLen - 2
            val payload = input.copyOfRange(payloadStart, payloadStart + payloadLen)

            val shouldStrip = when {
                marker == 0xE0 -> {
                    // Keep APP0 (JFIF) — matches standard original.jpg / minimal JPEG structure
                    false
                }
                marker == 0xEE -> {
                    // Keep APP14 (Adobe color transform flag) to avoid inverting CMYK/YCCK colors
                    false
                }
                marker == 0xE1 -> {
                    val key = nextKey("E1")
                    val remove = key !in keptBlockKeys
                    when {
                        BinaryHelpers.startsWith(payload, EXIF_HEADER) -> {
                            val parsed = BinaryHelpers.parseExifTiff(payload, EXIF_HEADER.size)
                            if (parsed.orientation in 1..8) exifOrientation = parsed.orientation
                            if (!remove) exifKept = true
                            findings.add(
                                MetadataFinding(
                                    category = MetadataCategory.EXIF,
                                    marker = "APP1 (EXIF)",
                                    sizeBytes = segLen + 2,
                                    fields = parsed.fields.ifEmpty { listOf("EXIF Block" to "$payloadLen bytes") },
                                    removed = remove,
                                    blockKey = key
                                )
                            )
                        }
                        BinaryHelpers.startsWith(payload, XMP_HEADER) ||
                            BinaryHelpers.startsWith(payload, XMP_EXT_HEADER) -> {
                            findings.add(
                                MetadataFinding(
                                    category = MetadataCategory.XMP,
                                    marker = "APP1 (XMP)",
                                    sizeBytes = segLen + 2,
                                    fields = extractXmpHints(payload),
                                    removed = remove,
                                    blockKey = key
                                )
                            )
                        }
                        else -> {
                            findings.add(
                                MetadataFinding(
                                    category = MetadataCategory.OTHER_ANCILLARY,
                                    marker = "APP1 (Custom)",
                                    sizeBytes = segLen + 2,
                                    fields = listOf("Payload" to "$payloadLen bytes"),
                                    removed = remove,
                                    blockKey = key
                                )
                            )
                        }
                    }
                    remove
                }
                marker == 0xE2 -> {
                    val isIcc = BinaryHelpers.startsWith(payload, ICC_HEADER)
                    val key = nextKey(if (isIcc) "E2_ICC" else "E2_VND")
                    if (isIcc) {
                        val defaultRemove = mode == CleanMode.DEEP_CLEAN
                        val remove = defaultRemove && key !in keptBlockKeys
                        findings.add(
                            MetadataFinding(
                                category = MetadataCategory.ICC_PROFILE,
                                marker = "APP2 (ICC_Profile)",
                                sizeBytes = segLen + 2,
                                fields = BinaryHelpers.parseIccFields(
                                    if (payload.size > 14) payload.copyOfRange(14, payload.size) else ByteArray(0)
                                ).ifEmpty { listOf("ICC_Profile" to "$payloadLen bytes") },
                                removed = remove,
                                blockKey = key
                            )
                        )
                        remove
                    } else {
                        val remove = key !in keptBlockKeys
                        findings.add(
                            MetadataFinding(
                                category = MetadataCategory.OTHER_ANCILLARY,
                                marker = "APP2 (Vendor)",
                                sizeBytes = segLen + 2,
                                fields = listOf("Data" to "$payloadLen bytes"),
                                removed = remove,
                                blockKey = key
                            )
                        )
                        remove
                    }
                }
                marker == 0xEB -> {
                    val key = nextKey("EB")
                    val remove = key !in keptBlockKeys
                    val fields = BinaryHelpers.parseC2paFields(payload)
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.C2PA_JUMBF,
                            marker = "APP11 (JUMBF / C2PA)",
                            sizeBytes = segLen + 2,
                            fields = fields,
                            removed = remove,
                            blockKey = key
                        )
                    )
                    remove
                }
                marker == 0xED -> {
                    val key = nextKey("ED")
                    val remove = key !in keptBlockKeys
                    val isPs = BinaryHelpers.startsWith(payload, PHOTOSHOP_HEADER)
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.IPTC_PHOTOSHOP,
                            marker = if (isPs) "APP13 (Photoshop / IPTC)" else "APP13 (IPTC)",
                            sizeBytes = segLen + 2,
                            fields = listOf("IPTC / 8BIM Block" to "$payloadLen bytes"),
                            removed = remove,
                            blockKey = key
                        )
                    )
                    remove
                }
                marker == 0xEC -> {
                    val key = nextKey("EC")
                    val remove = key !in keptBlockKeys
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.OTHER_ANCILLARY,
                            marker = "APP12 (PictureInfo / Ducky)",
                            sizeBytes = segLen + 2,
                            fields = listOf("Payload" to "$payloadLen bytes"),
                            removed = remove,
                            blockKey = key
                        )
                    )
                    remove
                }
                marker in 0xE3..0xEA || marker == 0xEF -> {
                    val appNum = marker - 0xE0
                    val key = nextKey("APP$appNum")
                    val remove = key !in keptBlockKeys
                    val isC2pa = BinaryHelpers.containsAscii(payload, "c2pa") ||
                        BinaryHelpers.containsAscii(payload, "jumb")
                    findings.add(
                        MetadataFinding(
                            category = if (isC2pa) MetadataCategory.C2PA_JUMBF else MetadataCategory.OTHER_ANCILLARY,
                            marker = "APP$appNum",
                            sizeBytes = segLen + 2,
                            fields = if (isC2pa) BinaryHelpers.parseC2paFields(payload) else listOf("Vendor Data" to "$payloadLen bytes"),
                            removed = remove,
                            blockKey = key
                        )
                    )
                    remove
                }
                marker == 0xFE -> {
                    val key = nextKey("COM")
                    val remove = key !in keptBlockKeys
                    val comment = String(payload, Charsets.UTF_8).replace(Regex("[\\x00-\\x1F]"), " ").trim()
                    findings.add(
                        MetadataFinding(
                            category = MetadataCategory.COMMENT,
                            marker = "COM (Comment)",
                            sizeBytes = segLen + 2,
                            fields = listOf("Comment" to if (comment.length > 64) comment.take(61) + "…" else comment.ifEmpty { "$payloadLen bytes" }),
                            removed = remove,
                            blockKey = key
                        )
                    )
                    remove
                }
                else -> false
            }

            if (!shouldStrip) {
                out.write(0xFF)
                out.write(marker)
                out.write(input, pos, segLen)
            }
            pos += segLen
        }

        // Check for hidden trailing data after EOI (often used to hide C2PA/AI/notes)
        if (reachedEoi && pos < input.size) {
            val key = "JPEG:trailing"
            val remove = key !in keptBlockKeys
            val trailingBytes = input.size - pos
            val trailingSlice = input.copyOfRange(pos, minOf(input.size, pos + 4096))
            val isC2pa = BinaryHelpers.containsAscii(trailingSlice, "c2pa") ||
                BinaryHelpers.containsAscii(trailingSlice, "jumb")
            findings.add(
                MetadataFinding(
                    category = MetadataCategory.TRAILING_DATA,
                    marker = if (isC2pa) "Trailing Data (C2PA / JUMBF)" else "Trailing Data after EOI",
                    sizeBytes = trailingBytes,
                    fields = listOf("Hidden Bytes" to "$trailingBytes bytes after FFD9"),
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
            format = ImageFormat.JPEG,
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

    /**
     * Scans entropy-coded JPEG scan data starting right after SOS header until an unescaped EOI (FF D9).
     * Properly handles byte stuffing (FF 00), fill bytes (FF FF), and restart markers (FF D0..D7).
     */
    private fun findEoiFromScan(data: ByteArray, start: Int): Int {
        var i = start
        while (i < data.size - 1) {
            if ((data[i].toInt() and 0xFF) == 0xFF) {
                var j = i + 1
                while (j < data.size && (data[j].toInt() and 0xFF) == 0xFF) {
                    j++
                }
                if (j >= data.size) return -1
                val next = data[j].toInt() and 0xFF
                if (next == 0x00 || next in 0xD0..0xD7) {
                    i = j + 1
                    continue
                }
                if (next == 0xD9) {
                    return j - 1
                }
                // Encountered another marker (rare multi-scan progressive JPEG with trailing DHT/SOS)
                if (j + 2 < data.size) {
                    val len = BinaryHelpers.u16BE(data, j + 1)
                    i = if (len >= 2) j + 1 + len else j + 1
                    continue
                }
                i = j + 1
            } else {
                i++
            }
        }
        return -1
    }

    private fun extractXmpHints(payload: ByteArray): List<Pair<String, String>> {
        val text = String(payload, Charsets.UTF_8)
        val hints = mutableListOf<Pair<String, String>>()
        val keys = listOf(
            "CreatorTool" to Regex("(?:xmp:CreatorTool|tiff:Software)=\"([^\"]+)\""),
            "DigitalSourceType" to Regex("DigitalSourceType[^>]*>([^<]+)<"),
            "InstanceID" to Regex("xmpMM:InstanceID=\"([^\"]+)\""),
            "DocumentID" to Regex("xmpMM:DocumentID=\"([^\"]+)\""),
            "Title" to Regex("dc:title[^>]*>.*?<rdf:li[^>]*>([^<]+)</rdf:li>")
        )
        for ((name, regex) in keys) {
            val match = regex.find(text)?.groupValues?.getOrNull(1)?.trim()
            if (!match.isNullOrEmpty()) hints.add(name to match.take(64))
        }
        if (text.contains("c2pa", ignoreCase = true)) {
            hints.add("C2PA Reference" to "Found in XMP packet")
        }
        return hints.ifEmpty { listOf("XMP Packet" to "${payload.size} bytes") }
    }
}
