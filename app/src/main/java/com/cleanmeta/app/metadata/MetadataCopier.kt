package com.cleanmeta.app.metadata

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin cross-format metadata extractor and injector.
 * Supports extracting copyable blocks from JPEG, PNG, WebP, and GIF (with normalized payloads
 * for cross-format transfer AND verbatim raw segments for exact same-format copies), and injecting
 * only the user-selected blocks into any supported target container format.
 */
object MetadataCopier {

    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val ICC_HEADER = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val RIFF_MAGIC = "RIFF".toByteArray(Charsets.US_ASCII)
    private val WEBP_MAGIC = "WEBP".toByteArray(Charsets.US_ASCII)
    private val JUMBF_APP11_HEADER = byteArrayOf(
        'J'.code.toByte(), 'P'.code.toByte(), 0x02, 0x11, 0x00, 0x00, 0x00, 0x01
    )

    private const val VP8X_FLAG_ICCP = 0x20
    private const val VP8X_FLAG_EXIF = 0x08
    private const val VP8X_FLAG_XMP = 0x04

    data class ExtractedBlock(
        val blockKey: String,
        val sourceFormat: ImageFormat,
        val category: MetadataCategory,
        val marker: String,
        val sizeBytes: Int,
        val fields: List<Pair<String, String>>,
        val normalizedPayload: ByteArray,
        val rawSegmentBytes: ByteArray = ByteArray(0),
        val originalTag: String = ""
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ExtractedBlock) return false
            return blockKey == other.blockKey &&
                sourceFormat == other.sourceFormat &&
                category == other.category &&
                marker == other.marker &&
                sizeBytes == other.sizeBytes
        }

        override fun hashCode(): Int = blockKey.hashCode() * 31 + sizeBytes
    }

    data class CopyOutcome(
        val targetFormat: ImageFormat,
        val outputBytes: ByteArray,
        val copiedBlocks: List<ExtractedBlock>,
        val skippedBlocks: List<Pair<ExtractedBlock, String>>,
        val resultingFindings: List<MetadataFinding>,
        val lossless: Boolean = true,
        val methodLabel: String = "Lossless Binary Copy"
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CopyOutcome) return false
            return targetFormat == other.targetFormat &&
                outputBytes.contentEquals(other.outputBytes) &&
                copiedBlocks == other.copiedBlocks &&
                skippedBlocks == other.skippedBlocks
        }

        override fun hashCode(): Int = outputBytes.contentHashCode()
    }

    /**
     * Extracts all copyable metadata blocks from JPEG, PNG, WebP, or GIF source bytes.
     * Reuses MetadataEngine.inspect() for consistent display fields & human-readable labels.
     */
    fun extract(input: ByteArray): Pair<ImageFormat, List<ExtractedBlock>> {
        val format = MetadataEngine.detectFormat(input)
        val findings = MetadataEngine.inspect(input, CleanMode.DEEP_CLEAN).findings
        val blocks = when (format) {
            ImageFormat.JPEG -> extractFromJpeg(input, findings)
            ImageFormat.PNG -> extractFromPng(input, findings)
            ImageFormat.WEBP -> extractFromWebp(input, findings)
            ImageFormat.GIF -> extractFromGif(input, findings)
            ImageFormat.OTHER -> emptyList()
        }
        return format to blocks
    }

    /**
     * Copies only [selectedBlocks] into [targetInput].
     * When [clearTargetFirst] is true, strips all existing target metadata before injecting.
     */
    fun copy(
        targetInput: ByteArray,
        selectedBlocks: List<ExtractedBlock>,
        clearTargetFirst: Boolean = true
    ): CopyOutcome {
        val targetFormat = MetadataEngine.detectFormat(targetInput)
        val baseBytes = if (clearTargetFirst && targetFormat != ImageFormat.OTHER) {
            MetadataEngine.strip(targetInput, CleanMode.DEEP_CLEAN).cleanedBytes
        } else {
            targetInput
        }

        if (selectedBlocks.isEmpty() || targetFormat == ImageFormat.OTHER) {
            val resulting = if (targetFormat != ImageFormat.OTHER) {
                MetadataEngine.inspect(baseBytes, CleanMode.DEEP_CLEAN).findings
            } else emptyList()
            return CopyOutcome(
                targetFormat = targetFormat,
                outputBytes = baseBytes,
                copiedBlocks = emptyList(),
                skippedBlocks = if (targetFormat == ImageFormat.OTHER) {
                    selectedBlocks.map { it to "Needs re-encode before injecting" }
                } else emptyList(),
                resultingFindings = resulting,
                lossless = targetFormat != ImageFormat.OTHER
            )
        }

        val result = when (targetFormat) {
            ImageFormat.JPEG -> injectIntoJpeg(baseBytes, selectedBlocks)
            ImageFormat.PNG -> injectIntoPng(baseBytes, selectedBlocks)
            ImageFormat.WEBP -> injectIntoWebp(baseBytes, selectedBlocks)
            ImageFormat.GIF -> injectIntoGif(baseBytes, selectedBlocks)
            ImageFormat.OTHER -> error("Handled above")
        }

        val resultingFindings = MetadataEngine.inspect(result.outputBytes, CleanMode.DEEP_CLEAN).findings
        return result.copy(resultingFindings = resultingFindings)
    }

    // -------------------------------------------------------------------------
    // Extraction
    // -------------------------------------------------------------------------

    private fun extractFromJpeg(input: ByteArray, findings: List<MetadataFinding>): List<ExtractedBlock> {
        val blocks = mutableListOf<ExtractedBlock>()
        var findingIdx = 0
        var pos = 2
        var reachedEoi = false

        while (pos < input.size) {
            if ((input[pos].toInt() and 0xFF) != 0xFF) break
            while (pos < input.size && (input[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= input.size) break
            val marker = input[pos].toInt() and 0xFF
            pos++

            if (marker == 0xD9) {
                reachedEoi = true
                break
            }
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xDA) {
                val sosLen = BinaryHelpers.u16BE(input, pos)
                val scanEnd = findJpegEoi(input, pos + sosLen)
                if (scanEnd >= 0) {
                    pos = scanEnd + 2
                    reachedEoi = true
                }
                break
            }

            if (pos + 2 > input.size) break
            val segLen = BinaryHelpers.u16BE(input, pos)
            if (segLen < 2 || pos + segLen > input.size) break

            val segStart = pos - 2
            val rawSeg = input.copyOfRange(segStart, pos + segLen)
            val payload = input.copyOfRange(pos + 2, pos + segLen)

            val isMetaMarker = marker in 0xE1..0xED || marker == 0xEF || marker == 0xFE
            if (isMetaMarker) {
                val f = findings.getOrNull(findingIdx)
                findingIdx++
                if (f != null) {
                    val normalized = when (f.category) {
                        MetadataCategory.EXIF ->
                            if (BinaryHelpers.startsWith(payload, EXIF_HEADER)) {
                                payload.copyOfRange(EXIF_HEADER.size, payload.size)
                            } else payload
                        MetadataCategory.XMP ->
                            if (BinaryHelpers.startsWith(payload, XMP_HEADER)) {
                                payload.copyOfRange(XMP_HEADER.size, payload.size)
                            } else payload
                        MetadataCategory.ICC_PROFILE ->
                            if (BinaryHelpers.startsWith(payload, ICC_HEADER) && payload.size > 14) {
                                payload.copyOfRange(14, payload.size)
                            } else payload
                        MetadataCategory.C2PA_JUMBF ->
                            if (marker == 0xEB && payload.size > 8 &&
                                payload[0] == 'J'.code.toByte() && payload[1] == 'P'.code.toByte()
                            ) {
                                payload.copyOfRange(8, payload.size)
                            } else payload
                        else -> payload
                    }
                    blocks.add(
                        ExtractedBlock(
                            blockKey = f.blockKey,
                            sourceFormat = ImageFormat.JPEG,
                            category = f.category,
                            marker = f.marker,
                            sizeBytes = f.sizeBytes,
                            fields = f.fields,
                            normalizedPayload = normalized,
                            rawSegmentBytes = rawSeg,
                            originalTag = marker.toString(16).uppercase()
                        )
                    )
                }
            }
            pos += segLen
        }

        if (reachedEoi && pos < input.size) {
            val f = findings.firstOrNull { it.blockKey == "JPEG:trailing" }
            if (f != null) {
                val tail = input.copyOfRange(pos, input.size)
                blocks.add(
                    ExtractedBlock(
                        blockKey = f.blockKey,
                        sourceFormat = ImageFormat.JPEG,
                        category = f.category,
                        marker = f.marker,
                        sizeBytes = tail.size,
                        fields = f.fields,
                        normalizedPayload = tail,
                        rawSegmentBytes = tail,
                        originalTag = "TRAILING"
                    )
                )
            }
        }
        return blocks
    }

    private fun extractFromPng(input: ByteArray, findings: List<MetadataFinding>): List<ExtractedBlock> {
        val blocks = mutableListOf<ExtractedBlock>()
        val critical = setOf("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "acTL", "fcTL", "fdAT")
        var findingIdx = 0
        var pos = 8
        var reachedIend = false

        while (pos + 12 <= input.size) {
            val lengthLong = BinaryHelpers.u32BE(input, pos)
            if (lengthLong < 0 || lengthLong > (input.size - pos - 12).toLong()) break
            val length = lengthLong.toInt()
            val chunkType = String(input, pos + 4, 4, StandardCharsets.US_ASCII)
            val totalSize = length + 12
            val data = input.copyOfRange(pos + 8, pos + 8 + length)
            val rawChunk = input.copyOfRange(pos, pos + totalSize)

            if (chunkType !in critical) {
                val f = findings.getOrNull(findingIdx)
                findingIdx++
                if (f != null) {
                    val normalized = when {
                        chunkType == "zTXt" && f.category == MetadataCategory.EXIF -> {
                            val nul = data.indexOf(0)
                            val inflated = if (nul >= 0 && nul + 2 <= data.size) {
                                BinaryHelpers.inflateSafe(data.copyOfRange(nul + 2, data.size))
                            } else null
                            val decoded = inflated?.let {
                                BinaryHelpers.decodeRawHexProfile(String(it, StandardCharsets.ISO_8859_1))
                            }
                            if (decoded != null) {
                                val off = if (BinaryHelpers.startsWith(decoded, EXIF_HEADER)) 6 else 0
                                decoded.copyOfRange(off, decoded.size)
                            } else data
                        }
                        chunkType == "iCCP" -> {
                            val nul = data.indexOf(0)
                            if (nul >= 0 && nul + 2 <= data.size) {
                                BinaryHelpers.inflateSafe(data.copyOfRange(nul + 2, data.size)) ?: data
                            } else data
                        }
                        chunkType == "iTXt" && f.category == MetadataCategory.XMP -> {
                            extractItxtText(data) ?: data
                        }
                        chunkType == "tEXt" -> {
                            val nul = data.indexOf(0)
                            if (nul >= 0) data.copyOfRange(nul + 1, data.size) else data
                        }
                        else -> data
                    }
                    blocks.add(
                        ExtractedBlock(
                            blockKey = f.blockKey,
                            sourceFormat = ImageFormat.PNG,
                            category = f.category,
                            marker = f.marker,
                            sizeBytes = f.sizeBytes,
                            fields = f.fields,
                            normalizedPayload = normalized,
                            rawSegmentBytes = rawChunk,
                            originalTag = chunkType
                        )
                    )
                }
            }
            pos += totalSize
            if (chunkType == "IEND") {
                reachedIend = true
                break
            }
        }

        if (reachedIend && pos < input.size) {
            val f = findings.firstOrNull { it.blockKey == "PNG:trailing" }
            if (f != null) {
                val tail = input.copyOfRange(pos, input.size)
                blocks.add(
                    ExtractedBlock(
                        blockKey = f.blockKey,
                        sourceFormat = ImageFormat.PNG,
                        category = f.category,
                        marker = f.marker,
                        sizeBytes = tail.size,
                        fields = f.fields,
                        normalizedPayload = tail,
                        rawSegmentBytes = tail,
                        originalTag = "TRAILING"
                    )
                )
            }
        }
        return blocks
    }

    private fun extractFromWebp(input: ByteArray, findings: List<MetadataFinding>): List<ExtractedBlock> {
        val blocks = mutableListOf<ExtractedBlock>()
        val riffSize = BinaryHelpers.u32LE(input, 4)
        val logicalEnd = minOf(input.size.toLong(), riffSize + 8L).toInt()
        val metaFourCCs = setOf("EXIF", "XMP ", "C2PA", "c2pa", "JUMB", "jumb", "ICCP")
        var findingIdx = 0
        var pos = 12

        while (pos + 8 <= logicalEnd) {
            val fourCC = String(input, pos, 4, StandardCharsets.US_ASCII)
            val chunkSizeLong = BinaryHelpers.u32LE(input, pos + 4)
            if (chunkSizeLong < 0 || pos + 8L + chunkSizeLong > input.size.toLong()) break
            val chunkSize = chunkSizeLong.toInt()
            val padded = chunkSize + (chunkSize and 1)
            val total = 8 + padded
            val payload = input.copyOfRange(pos + 8, pos + 8 + chunkSize)

            if (fourCC in metaFourCCs) {
                val f = findings.getOrNull(findingIdx)
                findingIdx++
                if (f != null) {
                    val normalized = if (fourCC == "EXIF" && BinaryHelpers.startsWith(payload, EXIF_HEADER)) {
                        payload.copyOfRange(EXIF_HEADER.size, payload.size)
                    } else payload
                    blocks.add(
                        ExtractedBlock(
                            blockKey = f.blockKey,
                            sourceFormat = ImageFormat.WEBP,
                            category = f.category,
                            marker = f.marker,
                            sizeBytes = f.sizeBytes,
                            fields = f.fields,
                            normalizedPayload = normalized,
                            rawSegmentBytes = input.copyOfRange(pos, minOf(pos + total, input.size)),
                            originalTag = fourCC
                        )
                    )
                }
            }
            pos += total
        }

        if (logicalEnd < input.size) {
            val f = findings.firstOrNull { it.blockKey == "WEBP:trailing" }
            if (f != null) {
                val tail = input.copyOfRange(logicalEnd, input.size)
                blocks.add(
                    ExtractedBlock(
                        blockKey = f.blockKey,
                        sourceFormat = ImageFormat.WEBP,
                        category = f.category,
                        marker = f.marker,
                        sizeBytes = tail.size,
                        fields = f.fields,
                        normalizedPayload = tail,
                        rawSegmentBytes = tail,
                        originalTag = "TRAILING"
                    )
                )
            }
        }
        return blocks
    }

    private fun extractFromGif(input: ByteArray, findings: List<MetadataFinding>): List<ExtractedBlock> {
        val blocks = mutableListOf<ExtractedBlock>()
        if (input.size < 14) return blocks
        val packed = input[10].toInt() and 0xFF
        val gctSize = if ((packed and 0x80) != 0) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        var pos = 13 + gctSize
        var findingIdx = 0
        var reachedTrailer = false

        fun skipSubBlocks(start: Int): Int {
            var p = start
            while (p < input.size) {
                val len = input[p].toInt() and 0xFF
                p++
                if (len == 0) return p
                p += len
            }
            return input.size
        }

        fun readSubBlockPayload(start: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var p = start
            while (p < input.size) {
                val len = input[p].toInt() and 0xFF
                p++
                if (len == 0) break
                out.write(input, p, minOf(len, input.size - p))
                p += len
            }
            return out.toByteArray()
        }

        while (pos < input.size) {
            when (input[pos].toInt() and 0xFF) {
                0x3B -> {
                    pos++
                    reachedTrailer = true
                    break
                }
                0x2C -> {
                    if (pos + 10 > input.size) break
                    val imgPacked = input[pos + 9].toInt() and 0xFF
                    val lctSize = if ((imgPacked and 0x80) != 0) 3 * (1 shl ((imgPacked and 0x07) + 1)) else 0
                    pos += 10 + lctSize + 1
                    pos = skipSubBlocks(pos)
                }
                0x21 -> {
                    if (pos + 2 > input.size) break
                    val extStart = pos
                    val label = input[pos + 1].toInt() and 0xFF
                    pos += 2
                    when (label) {
                        0xFE -> {
                            val payload = readSubBlockPayload(pos)
                            pos = skipSubBlocks(pos)
                            val f = findings.getOrNull(findingIdx)
                            findingIdx++
                            if (f != null) {
                                blocks.add(
                                    ExtractedBlock(
                                        blockKey = f.blockKey,
                                        sourceFormat = ImageFormat.GIF,
                                        category = f.category,
                                        marker = f.marker,
                                        sizeBytes = pos - extStart,
                                        fields = f.fields,
                                        normalizedPayload = payload,
                                        rawSegmentBytes = input.copyOfRange(extStart, minOf(pos, input.size)),
                                        originalTag = "COM"
                                    )
                                )
                            }
                        }
                        0xFF -> {
                            if (pos >= input.size) break
                            val appLen = input[pos].toInt() and 0xFF
                            val appId = if (pos + 1 + appLen <= input.size) {
                                String(input, pos + 1, appLen, StandardCharsets.US_ASCII)
                            } else ""
                            val payload = readSubBlockPayload(pos + 1 + appLen)
                            pos = skipSubBlocks(pos + 1 + appLen)
                            if (!appId.startsWith("NETSCAPE") && !appId.startsWith("ANIMEXTS")) {
                                val f = findings.getOrNull(findingIdx)
                                findingIdx++
                                if (f != null) {
                                    blocks.add(
                                        ExtractedBlock(
                                            blockKey = f.blockKey,
                                            sourceFormat = ImageFormat.GIF,
                                            category = f.category,
                                            marker = f.marker,
                                            sizeBytes = pos - extStart,
                                            fields = f.fields,
                                            normalizedPayload = payload,
                                            rawSegmentBytes = input.copyOfRange(extStart, minOf(pos, input.size)),
                                            originalTag = appId
                                        )
                                    )
                                }
                            }
                        }
                        else -> pos = skipSubBlocks(pos)
                    }
                }
                else -> break
            }
        }

        if (reachedTrailer && pos < input.size) {
            val f = findings.firstOrNull { it.blockKey == "GIF:trailing" }
            if (f != null) {
                val tail = input.copyOfRange(pos, input.size)
                blocks.add(
                    ExtractedBlock(
                        blockKey = f.blockKey,
                        sourceFormat = ImageFormat.GIF,
                        category = f.category,
                        marker = f.marker,
                        sizeBytes = tail.size,
                        fields = f.fields,
                        normalizedPayload = tail,
                        rawSegmentBytes = tail,
                        originalTag = "TRAILING"
                    )
                )
            }
        }
        return blocks
    }

    // -------------------------------------------------------------------------
    // Injection
    // -------------------------------------------------------------------------

    private fun injectIntoJpeg(target: ByteArray, blocks: List<ExtractedBlock>): CopyOutcome {
        val copied = mutableListOf<ExtractedBlock>()
        val skipped = mutableListOf<Pair<ExtractedBlock, String>>()
        val headerBuf = ByteArrayOutputStream()
        val trailingBuf = ByteArrayOutputStream()

        fun writeJpegSeg(marker: Int, payload: ByteArray) {
            headerBuf.write(0xFF)
            headerBuf.write(marker)
            val len = payload.size + 2
            headerBuf.write((len shr 8) and 0xFF)
            headerBuf.write(len and 0xFF)
            headerBuf.write(payload)
        }

        for (block in blocks) {
            if (block.category == MetadataCategory.TRAILING_DATA) {
                trailingBuf.write(block.normalizedPayload)
                copied.add(block)
                continue
            }

            if (block.sourceFormat == ImageFormat.JPEG && block.rawSegmentBytes.isNotEmpty()) {
                headerBuf.write(block.rawSegmentBytes)
                copied.add(block)
                continue
            }

            when (block.category) {
                MetadataCategory.EXIF -> {
                    val payload = EXIF_HEADER + block.normalizedPayload
                    if (payload.size <= 65533) {
                        writeJpegSeg(0xE1, payload)
                        copied.add(block)
                    } else skipped.add(block to "EXIF exceeds JPEG 64 KB segment limit")
                }
                MetadataCategory.XMP -> {
                    val payload = XMP_HEADER + block.normalizedPayload
                    if (payload.size <= 65533) {
                        writeJpegSeg(0xE1, payload)
                        copied.add(block)
                    } else skipped.add(block to "XMP exceeds JPEG 64 KB segment limit")
                }
                MetadataCategory.ICC_PROFILE -> {
                    val maxChunk = 65519
                    val data = block.normalizedPayload
                    val totalChunks = (data.size + maxChunk - 1) / maxChunk
                    if (totalChunks in 1..255) {
                        for (i in 0 until totalChunks) {
                            val start = i * maxChunk
                            val end = minOf(start + maxChunk, data.size)
                            val chunk = ByteArrayOutputStream()
                            chunk.write(ICC_HEADER)
                            chunk.write(i + 1)
                            chunk.write(totalChunks)
                            chunk.write(data, start, end - start)
                            writeJpegSeg(0xE2, chunk.toByteArray())
                        }
                        copied.add(block)
                    } else skipped.add(block to "ICC profile too large for JPEG")
                }
                MetadataCategory.C2PA_JUMBF -> {
                    val payload = JUMBF_APP11_HEADER + block.normalizedPayload
                    if (payload.size <= 65533) {
                        writeJpegSeg(0xEB, payload)
                        copied.add(block)
                    } else skipped.add(block to "C2PA manifest exceeds single JPEG APP11 segment (64 KB)")
                }
                MetadataCategory.COMMENT, MetadataCategory.TEXT_CHUNK -> {
                    val data = block.normalizedPayload
                    if (data.size <= 65533) {
                        writeJpegSeg(0xFE, data)
                        copied.add(block)
                    } else skipped.add(block to "Text exceeds JPEG COM segment limit")
                }
                else -> skipped.add(block to "Not natively supported in JPEG container")
            }
        }

        // Insert right after SOI (and after APP0 JFIF if present)
        val out = ByteArrayOutputStream(target.size + headerBuf.size() + trailingBuf.size())
        out.write(0xFF)
        out.write(0xD8)
        var insertPos = 2
        if (insertPos + 4 <= target.size &&
            (target[insertPos].toInt() and 0xFF) == 0xFF &&
            (target[insertPos + 1].toInt() and 0xFF) == 0xE0
        ) {
            val app0Len = BinaryHelpers.u16BE(target, insertPos + 2)
            if (insertPos + 2 + app0Len <= target.size) {
                out.write(target, insertPos, 2 + app0Len)
                insertPos += 2 + app0Len
            }
        }
        out.write(headerBuf.toByteArray())
        out.write(target, insertPos, target.size - insertPos)
        if (trailingBuf.size() > 0) {
            out.write(trailingBuf.toByteArray())
        }

        return CopyOutcome(
            targetFormat = ImageFormat.JPEG,
            outputBytes = out.toByteArray(),
            copiedBlocks = copied,
            skippedBlocks = skipped,
            resultingFindings = emptyList()
        )
    }

    private fun injectIntoPng(target: ByteArray, blocks: List<ExtractedBlock>): CopyOutcome {
        val copied = mutableListOf<ExtractedBlock>()
        val skipped = mutableListOf<Pair<ExtractedBlock, String>>()
        val chunkBuf = ByteArrayOutputStream()
        val trailingBuf = ByteArrayOutputStream()

        fun writePngChunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
            BinaryHelpers.writeU32BE(chunkBuf, data.size.toLong())
            chunkBuf.write(typeBytes)
            chunkBuf.write(data)
            BinaryHelpers.writeU32BE(chunkBuf, BinaryHelpers.crc32(typeBytes, data))
        }

        for (block in blocks) {
            if (block.category == MetadataCategory.TRAILING_DATA) {
                trailingBuf.write(block.normalizedPayload)
                copied.add(block)
                continue
            }

            if (block.sourceFormat == ImageFormat.PNG && block.rawSegmentBytes.isNotEmpty()) {
                chunkBuf.write(block.rawSegmentBytes)
                copied.add(block)
                continue
            }

            when (block.category) {
                MetadataCategory.EXIF -> {
                    writePngChunk("eXIf", block.normalizedPayload)
                    copied.add(block)
                }
                MetadataCategory.XMP -> {
                    val data = ByteArrayOutputStream().apply {
                        write("XML:com.adobe.xmp".toByteArray(StandardCharsets.ISO_8859_1))
                        write(byteArrayOf(0, 0, 0, 0, 0)) // NUL, compFlag=0, compMethod=0, langNUL, transNUL
                        write(block.normalizedPayload)
                    }.toByteArray()
                    writePngChunk("iTXt", data)
                    copied.add(block)
                }
                MetadataCategory.ICC_PROFILE -> {
                    val compressed = BinaryHelpers.deflateSafe(block.normalizedPayload)
                    val data = ByteArrayOutputStream().apply {
                        write("ICC Profile".toByteArray(StandardCharsets.ISO_8859_1))
                        write(0)
                        write(0)
                        write(compressed)
                    }.toByteArray()
                    writePngChunk("iCCP", data)
                    copied.add(block)
                }
                MetadataCategory.C2PA_JUMBF -> {
                    writePngChunk("caBX", block.normalizedPayload)
                    copied.add(block)
                }
                MetadataCategory.COMMENT, MetadataCategory.TEXT_CHUNK -> {
                    val data = ByteArrayOutputStream().apply {
                        write("Comment".toByteArray(StandardCharsets.ISO_8859_1))
                        write(0)
                        write(block.normalizedPayload)
                    }.toByteArray()
                    writePngChunk("tEXt", data)
                    copied.add(block)
                }
                else -> skipped.add(block to "Not natively supported in PNG container")
            }
        }

        val out = ByteArrayOutputStream(target.size + chunkBuf.size() + trailingBuf.size())
        out.write(PNG_SIGNATURE)
        var pos = 8
        var injected = false
        while (pos + 12 <= target.size) {
            val len = BinaryHelpers.u32BE(target, pos).toInt()
            val chunkType = String(target, pos + 4, 4, StandardCharsets.US_ASCII)
            val total = len + 12
            if (pos + total > target.size) break
            out.write(target, pos, total)
            pos += total
            if (chunkType == "IHDR" && !injected) {
                out.write(chunkBuf.toByteArray())
                injected = true
            }
            if (chunkType == "IEND") break
        }
        if (trailingBuf.size() > 0) out.write(trailingBuf.toByteArray())

        return CopyOutcome(
            targetFormat = ImageFormat.PNG,
            outputBytes = out.toByteArray(),
            copiedBlocks = copied,
            skippedBlocks = skipped,
            resultingFindings = emptyList()
        )
    }

    private fun injectIntoWebp(target: ByteArray, blocks: List<ExtractedBlock>): CopyOutcome {
        val copied = mutableListOf<ExtractedBlock>()
        val skipped = mutableListOf<Pair<ExtractedBlock, String>>()
        val metaChunks = ByteArrayOutputStream()
        val trailingBuf = ByteArrayOutputStream()

        var addIccp = false
        var addExif = false
        var addXmp = false

        fun writeRiffChunk(out: ByteArrayOutputStream, fourCC: String, payload: ByteArray) {
            out.write(fourCC.toByteArray(StandardCharsets.US_ASCII))
            BinaryHelpers.writeU32LE(out, payload.size.toLong())
            out.write(payload)
            if ((payload.size and 1) == 1) out.write(0)
        }

        for (block in blocks) {
            when (block.category) {
                MetadataCategory.TRAILING_DATA -> {
                    trailingBuf.write(block.normalizedPayload)
                    copied.add(block)
                }
                MetadataCategory.EXIF -> {
                    writeRiffChunk(metaChunks, "EXIF", block.normalizedPayload)
                    addExif = true
                    copied.add(block)
                }
                MetadataCategory.XMP -> {
                    writeRiffChunk(metaChunks, "XMP ", block.normalizedPayload)
                    addXmp = true
                    copied.add(block)
                }
                MetadataCategory.ICC_PROFILE -> {
                    writeRiffChunk(metaChunks, "ICCP", block.normalizedPayload)
                    addIccp = true
                    copied.add(block)
                }
                MetadataCategory.C2PA_JUMBF -> {
                    val tag = if (block.sourceFormat == ImageFormat.WEBP && block.originalTag.length == 4) {
                        block.originalTag
                    } else "C2PA"
                    writeRiffChunk(metaChunks, tag, block.normalizedPayload)
                    copied.add(block)
                }
                else -> skipped.add(block to "Not natively supported in WebP container")
            }
        }

        val riffSize = BinaryHelpers.u32LE(target, 4)
        val logicalEnd = minOf(target.size.toLong(), riffSize + 8L).toInt()
        val existingChunks = mutableListOf<Pair<String, ByteArray>>()
        var vp8xFlags = 0
        var hasVp8x = false
        var vp8xPayload = ByteArray(10)
        var pos = 12
        var width = 1
        var height = 1

        while (pos + 8 <= logicalEnd) {
            val fourCC = String(target, pos, 4, StandardCharsets.US_ASCII)
            val sz = BinaryHelpers.u32LE(target, pos + 4).toInt()
            val padded = sz + (sz and 1)
            if (pos + 8 + sz > target.size) break
            val payload = target.copyOfRange(pos + 8, pos + 8 + sz)
            when (fourCC) {
                "VP8X" -> {
                    hasVp8x = true
                    vp8xPayload = payload.copyOf(10)
                    vp8xFlags = vp8xPayload[0].toInt() and 0xFF
                }
                "VP8 " -> {
                    val dims = readVp8Dimensions(payload)
                    if (dims != null) { width = dims.first; height = dims.second }
                    existingChunks.add(fourCC to payload)
                }
                "VP8L" -> {
                    val dims = readVp8LDimensions(payload)
                    if (dims != null) { width = dims.first; height = dims.second }
                    existingChunks.add(fourCC to payload)
                }
                else -> existingChunks.add(fourCC to payload)
            }
            pos += 8 + padded
        }

        val body = ByteArrayOutputStream()
        body.write(WEBP_MAGIC)

        if (addExif || addXmp || addIccp || hasVp8x) {
            if (!hasVp8x) {
                val wMinus1 = (width - 1).coerceIn(0, 0xFFFFFF)
                val hMinus1 = (height - 1).coerceIn(0, 0xFFFFFF)
                vp8xPayload = ByteArray(10).apply {
                    this[4] = (wMinus1 and 0xFF).toByte()
                    this[5] = ((wMinus1 shr 8) and 0xFF).toByte()
                    this[6] = ((wMinus1 shr 16) and 0xFF).toByte()
                    this[7] = (hMinus1 and 0xFF).toByte()
                    this[8] = ((hMinus1 shr 8) and 0xFF).toByte()
                    this[9] = ((hMinus1 shr 16) and 0xFF).toByte()
                }
            }
            if (addIccp) vp8xFlags = vp8xFlags or VP8X_FLAG_ICCP
            if (addExif) vp8xFlags = vp8xFlags or VP8X_FLAG_EXIF
            if (addXmp) vp8xFlags = vp8xFlags or VP8X_FLAG_XMP
            vp8xPayload[0] = vp8xFlags.toByte()
            writeRiffChunk(body, "VP8X", vp8xPayload)
        }

        existingChunks.forEach { (cc, data) -> writeRiffChunk(body, cc, data) }
        body.write(metaChunks.toByteArray())

        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream(bodyBytes.size + 8 + trailingBuf.size())
        out.write(RIFF_MAGIC)
        BinaryHelpers.writeU32LE(out, bodyBytes.size.toLong())
        out.write(bodyBytes)
        if (trailingBuf.size() > 0) out.write(trailingBuf.toByteArray())

        return CopyOutcome(
            targetFormat = ImageFormat.WEBP,
            outputBytes = out.toByteArray(),
            copiedBlocks = copied,
            skippedBlocks = skipped,
            resultingFindings = emptyList()
        )
    }

    private fun injectIntoGif(target: ByteArray, blocks: List<ExtractedBlock>): CopyOutcome {
        val copied = mutableListOf<ExtractedBlock>()
        val skipped = mutableListOf<Pair<ExtractedBlock, String>>()
        val extBuf = ByteArrayOutputStream()
        val trailingBuf = ByteArrayOutputStream()

        fun writeSubBlocks(out: ByteArrayOutputStream, data: ByteArray) {
            var off = 0
            while (off < data.size) {
                val len = minOf(255, data.size - off)
                out.write(len)
                out.write(data, off, len)
                off += len
            }
            out.write(0)
        }

        for (block in blocks) {
            when {
                block.category == MetadataCategory.TRAILING_DATA -> {
                    trailingBuf.write(block.normalizedPayload)
                    copied.add(block)
                }
                block.sourceFormat == ImageFormat.GIF && block.rawSegmentBytes.isNotEmpty() -> {
                    extBuf.write(block.rawSegmentBytes)
                    copied.add(block)
                }
                block.category == MetadataCategory.COMMENT || block.category == MetadataCategory.TEXT_CHUNK -> {
                    extBuf.write(0x21)
                    extBuf.write(0xFE)
                    writeSubBlocks(extBuf, block.normalizedPayload)
                    copied.add(block)
                }
                block.category == MetadataCategory.XMP -> {
                    extBuf.write(0x21)
                    extBuf.write(0xFF)
                    extBuf.write(11)
                    extBuf.write("XMP DataXMP".toByteArray(StandardCharsets.US_ASCII))
                    writeSubBlocks(extBuf, block.normalizedPayload)
                    copied.add(block)
                }
                block.category == MetadataCategory.C2PA_JUMBF -> {
                    extBuf.write(0x21)
                    extBuf.write(0xFF)
                    extBuf.write(11)
                    extBuf.write("C2PA    1.0".toByteArray(StandardCharsets.US_ASCII))
                    writeSubBlocks(extBuf, block.normalizedPayload)
                    copied.add(block)
                }
                else -> skipped.add(block to "GIF format does not support ${block.category.title}")
            }
        }

        val out = ByteArrayOutputStream(target.size + extBuf.size() + trailingBuf.size())
        val trailerIdx = findGifTrailerIndex(target)
        if (trailerIdx >= 0) {
            out.write(target, 0, trailerIdx)
            out.write(extBuf.toByteArray())
            out.write(0x3B)
        } else {
            out.write(target)
            out.write(extBuf.toByteArray())
        }
        if (trailingBuf.size() > 0) out.write(trailingBuf.toByteArray())

        return CopyOutcome(
            targetFormat = ImageFormat.GIF,
            outputBytes = out.toByteArray(),
            copiedBlocks = copied,
            skippedBlocks = skipped,
            resultingFindings = emptyList()
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun extractItxtText(data: ByteArray): ByteArray? {
        val kwEnd = data.indexOf(0)
        if (kwEnd < 0 || kwEnd + 3 > data.size) return null
        val compFlag = BinaryHelpers.u8(data, kwEnd + 1)
        var p = kwEnd + 3
        val langEnd = (p until data.size).firstOrNull { data[it].toInt() == 0 } ?: return null
        p = langEnd + 1
        val transEnd = (p until data.size).firstOrNull { data[it].toInt() == 0 } ?: return null
        p = transEnd + 1
        val rawText = data.copyOfRange(p, data.size)
        return if (compFlag == 1) BinaryHelpers.inflateSafe(rawText) else rawText
    }

    private fun findJpegEoi(data: ByteArray, start: Int): Int {
        var i = start
        while (i < data.size - 1) {
            if ((data[i].toInt() and 0xFF) == 0xFF) {
                var j = i + 1
                while (j < data.size && (data[j].toInt() and 0xFF) == 0xFF) j++
                if (j >= data.size) return -1
                val next = data[j].toInt() and 0xFF
                if (next == 0x00 || next in 0xD0..0xD7) { i = j + 1; continue }
                if (next == 0xD9) return j - 1
                if (j + 2 < data.size) {
                    val len = BinaryHelpers.u16BE(data, j + 1)
                    i = if (len >= 2) j + 1 + len else j + 1
                    continue
                }
                i = j + 1
            } else i++
        }
        return -1
    }

    private fun findGifTrailerIndex(data: ByteArray): Int {
        if (data.size < 14) return -1
        val packed = data[10].toInt() and 0xFF
        val gct = if ((packed and 0x80) != 0) 3 * (1 shl ((packed and 0x07) + 1)) else 0
        var pos = 13 + gct
        fun skipSub(s: Int): Int {
            var p = s
            while (p < data.size) {
                val n = data[p].toInt() and 0xFF
                p++
                if (n == 0) return p
                p += n
            }
            return data.size
        }
        while (pos < data.size) {
            when (data[pos].toInt() and 0xFF) {
                0x3B -> return pos
                0x2C -> {
                    if (pos + 10 > data.size) return -1
                    val ip = data[pos + 9].toInt() and 0xFF
                    val lct = if ((ip and 0x80) != 0) 3 * (1 shl ((ip and 0x07) + 1)) else 0
                    pos = skipSub(pos + 10 + lct + 1)
                }
                0x21 -> {
                    if (pos + 2 > data.size) return -1
                    val label = data[pos + 1].toInt() and 0xFF
                    pos += 2
                    pos = if (label == 0xFF && pos < data.size) {
                        val appLen = data[pos].toInt() and 0xFF
                        skipSub(pos + 1 + appLen)
                    } else skipSub(pos)
                }
                else -> return -1
            }
        }
        return -1
    }

    private fun readVp8Dimensions(payload: ByteArray): Pair<Int, Int>? {
        if (payload.size < 10) return null
        if ((payload[3].toInt() and 0xFF) != 0x9D ||
            (payload[4].toInt() and 0xFF) != 0x01 ||
            (payload[5].toInt() and 0xFF) != 0x2A
        ) return null
        val w = BinaryHelpers.u16LE(payload, 6) and 0x3FFF
        val h = BinaryHelpers.u16LE(payload, 8) and 0x3FFF
        return if (w > 0 && h > 0) w to h else null
    }

    private fun readVp8LDimensions(payload: ByteArray): Pair<Int, Int>? {
        if (payload.size < 5 || (payload[0].toInt() and 0xFF) != 0x2F) return null
        val b1 = payload[1].toInt() and 0xFF
        val b2 = payload[2].toInt() and 0xFF
        val b3 = payload[3].toInt() and 0xFF
        val b4 = payload[4].toInt() and 0xFF
        val w = 1 + (b1 or ((b2 and 0x3F) shl 8))
        val h = 1 + ((b2 shr 6) or (b3 shl 2) or ((b4 and 0x0F) shl 10))
        return if (w > 0 && h > 0) w to h else null
    }
}
