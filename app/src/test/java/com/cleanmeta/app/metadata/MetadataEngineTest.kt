package com.cleanmeta.app.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater

class MetadataEngineTest {

    @Test
    fun chatGptPng_removesCaBxC2paAndTrailingBytes() {
        val c2paPayload = (
            "jumb\u0000\u0000\u0000\u001Ejumdc2pa" +
                "urn:c2pa:d50d0947-752b-4c3f-afc3-5ca4e6b34586 " +
                "xmp:iid:66dff749-0c1f-4171-8de8-026a61b2fe75 " +
                "self#jumbf=/c2pa/urn:c2pa:d50d0947-752b-4c3f-afc3-5ca4e6b34586/c2pa.signature " +
                "c2pa.created c2pa.watermarked.unbound ChatGPT gpt-image " +
                "OpenAI Media Service API sha256 sigTst ocspVals " +
                "http://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia"
            ).toByteArray(StandardCharsets.ISO_8859_1)

        val png = buildPng(
            listOf(
                "IHDR" to byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0),
                "caBX" to c2paPayload,
                "IDAT" to byteArrayOf(0x78, 0x9C.toByte(), 0x63, 0x60, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01),
                "IEND" to ByteArray(0)
            ),
            trailing = "HIDDEN_TRAILING_C2PA".toByteArray(StandardCharsets.US_ASCII)
        )

        val outcome = MetadataEngine.strip(png, CleanMode.MATCH_ORIGINAL)
        assertEquals(ImageFormat.PNG, outcome.format)
        assertTrue(outcome.isVerifiedClean)
        assertTrue(outcome.bytesRemoved > c2paPayload.size)
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "caBX"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "ChatGPT"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "OpenAI"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "HIDDEN_TRAILING_C2PA"))
        assertTrue(BinaryHelpers.containsAscii(outcome.cleanedBytes, "IHDR"))
        assertTrue(BinaryHelpers.containsAscii(outcome.cleanedBytes, "IDAT"))
        assertTrue(BinaryHelpers.containsAscii(outcome.cleanedBytes, "IEND"))

        val c2paFinding = outcome.findings.firstOrNull { it.category == MetadataCategory.C2PA_JUMBF }
        assertTrue(c2paFinding != null && c2paFinding.removed)
        assertTrue(c2paFinding!!.fields.any { it.second.contains("ChatGPT") })
    }

    @Test
    fun geminiPng_removesSbitAndZtxtRawApp1Picasa() {
        val tiff = buildMinimalTiffLE(
            software = "Picasa",
            uniqueId = "68965bd4ddae57e40000000000000000",
            orientation = 1
        )
        val rawProfile = buildString {
            append("\nAPP1\n")
            append(tiff.size + 6)
            append("\n")
            val exif = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
            exif.forEach { append(String.format("%02x", it.toInt() and 0xFF)) }
            append("\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)

        val ztxtOut = ByteArrayOutputStream()
        ztxtOut.write("Raw profile type APP1".toByteArray(StandardCharsets.ISO_8859_1))
        ztxtOut.write(0) // null terminator
        ztxtOut.write(0) // compression method (zlib)
        ztxtOut.write(deflate(rawProfile))

        val png = buildPng(
            listOf(
                "IHDR" to byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0),
                "sBIT" to byteArrayOf(8, 8, 8),
                "zTXt" to ztxtOut.toByteArray(),
                "IDAT" to byteArrayOf(1, 2, 3, 4),
                "IEND" to ByteArray(0)
            )
        )

        val outcome = MetadataEngine.strip(png, CleanMode.MATCH_ORIGINAL)
        assertEquals(ImageFormat.PNG, outcome.format)
        assertTrue(outcome.isVerifiedClean)
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "sBIT"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "zTXt"))
        assertTrue(outcome.findings.any { it.marker.contains("sBIT") && it.removed })
        val exifFinding = outcome.findings.firstOrNull { it.category == MetadataCategory.EXIF }
        assertTrue(exifFinding != null && exifFinding.removed)
        assertTrue(exifFinding!!.fields.any { it.first == "Software" && it.second == "Picasa" })
        assertTrue(exifFinding.fields.any { it.first == "ImageUniqueID" && it.second.startsWith("68965bd4") })
    }

    @Test
    fun claudeJpeg_removesApp11C2paAndKeepsJfifAndScanData() {
        val jfifPayload = byteArrayOf(0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00)
        val app11Payload = (
            "JP\u0002\u0011\u0000\u0000\u0000\u0001jumbjumdc2pa" +
                "parentOf c2pa.opened com.anthropic.claude.provided Claude Anthropic Files " +
                "Claude provided this file at the request of a user and may have created or modified the file contents. " +
                "xmp:iid:5d293ff7-2b49-4252-90f0-6295d9daabd1 " +
                "c2pa.assertions/c2pa.ingredient.v3"
            ).toByteArray(StandardCharsets.ISO_8859_1)
        val scanData = byteArrayOf(0x01, 0x02, 0xFF.toByte(), 0x00, 0x03, 0x04)

        val jpg = buildJpeg(
            listOf(
                0xE0 to jfifPayload,
                0xEB to app11Payload,
                0xFE to "AI secret comment".toByteArray(Charsets.UTF_8)
            ),
            scanData = scanData,
            trailing = "TRAILING_SECRET".toByteArray(Charsets.US_ASCII)
        )

        val outcome = MetadataEngine.strip(jpg, CleanMode.MATCH_ORIGINAL)
        assertEquals(ImageFormat.JPEG, outcome.format)
        assertTrue(outcome.isVerifiedClean)
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "Claude"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "Anthropic"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "AI secret comment"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "TRAILING_SECRET"))
        assertTrue(BinaryHelpers.containsAscii(outcome.cleanedBytes, "JFIF"))
        // Scan data byte-stuffing FF 00 preserved intact
        assertTrue(outcome.cleanedBytes.toList().windowed(2).any { (it[0].toInt() and 0xFF) == 0xFF && (it[1].toInt() and 0xFF) == 0x00 })
        // Ends strictly with EOI FF D9
        val n = outcome.cleanedBytes.size
        assertEquals(0xFF, outcome.cleanedBytes[n - 2].toInt() and 0xFF)
        assertEquals(0xD9, outcome.cleanedBytes[n - 1].toInt() and 0xFF)
    }

    @Test
    fun originalJpeg_iccKeptInMatchOriginalAndRemovedInDeepClean() {
        val tiff = buildMinimalTiffLE(software = "Android Gallery", uniqueId = null, orientation = 6)
        val app1 = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
        val iccPayload = ByteArray(160).apply {
            val header = "ICC_PROFILE\u0000\u0001\u0001".toByteArray(Charsets.US_ASCII)
            System.arraycopy(header, 0, this, 0, header.size)
            val desc = "Display P3".toByteArray(Charsets.US_ASCII)
            System.arraycopy(desc, 0, this, 128, desc.size)
        }
        val jpg = buildJpeg(
            listOf(
                0xE1 to app1,
                0xE2 to iccPayload
            ),
            scanData = byteArrayOf(0x11, 0x22, 0x33)
        )

        val matchOutcome = MetadataEngine.strip(jpg, CleanMode.MATCH_ORIGINAL)
        assertEquals(6, matchOutcome.exifOrientation)
        assertTrue(matchOutcome.isVerifiedClean)
        assertFalse(BinaryHelpers.containsAscii(matchOutcome.cleanedBytes, "Android Gallery"))
        assertTrue(BinaryHelpers.containsAscii(matchOutcome.cleanedBytes, "ICC_PROFILE"))

        val reclassifiedToDeep = MetadataEngine.reclassifyForMode(matchOutcome.findings, CleanMode.DEEP_CLEAN)
        assertTrue(reclassifiedToDeep.all { it.removed })
        val reclassifiedBack = MetadataEngine.reclassifyForMode(reclassifiedToDeep, CleanMode.MATCH_ORIGINAL)
        assertTrue(reclassifiedBack.first { it.category == MetadataCategory.EXIF }.removed)
        assertFalse(reclassifiedBack.first { it.category == MetadataCategory.ICC_PROFILE }.removed)

        val deepOutcome = MetadataEngine.strip(jpg, CleanMode.DEEP_CLEAN)
        assertTrue(deepOutcome.isVerifiedClean)
        assertFalse(BinaryHelpers.containsAscii(deepOutcome.cleanedBytes, "ICC_PROFILE"))
        assertFalse(BinaryHelpers.containsAscii(deepOutcome.cleanedBytes, "Display P3"))

        // Idempotent second pass
        val secondPass = MetadataEngine.strip(deepOutcome.cleanedBytes, CleanMode.DEEP_CLEAN)
        assertTrue(deepOutcome.cleanedBytes.contentEquals(secondPass.cleanedBytes))
    }

    @Test
    fun webp_stripsExifXmpC2paAndClearsVp8xFlags() {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        // VP8X with ICCP (0x20) + EXIF (0x08) + XMP (0x04)
        val vp8x = ByteArray(10).apply { this[0] = (0x20 or 0x08 or 0x04).toByte() }
        writeRiffChunk(body, "VP8X", vp8x)
        writeRiffChunk(body, "ICCP", "Display P3 ICC".toByteArray(Charsets.US_ASCII))
        writeRiffChunk(body, "VP8 ", byteArrayOf(1, 2, 3, 4))
        writeRiffChunk(body, "EXIF", ("Exif\u0000\u0000".toByteArray() + buildMinimalTiffLE("AI", "abc", 1)))
        writeRiffChunk(body, "XMP ", "<xmp>secret</xmp>".toByteArray(Charsets.US_ASCII))
        writeRiffChunk(body, "C2PA", "jumdc2pa Claude".toByteArray(Charsets.US_ASCII))

        val bodyBytes = body.toByteArray()
        val full = ByteArrayOutputStream()
        full.write("RIFF".toByteArray(Charsets.US_ASCII))
        BinaryHelpers.writeU32LE(full, bodyBytes.size.toLong())
        full.write(bodyBytes)
        full.write("EXTRA_TAIL".toByteArray(Charsets.US_ASCII))

        val deep = MetadataEngine.strip(full.toByteArray(), CleanMode.DEEP_CLEAN)
        assertEquals(ImageFormat.WEBP, deep.format)
        assertTrue(deep.isVerifiedClean)
        assertEquals(deep.cleanedBytes.size.toLong() - 8L, BinaryHelpers.u32LE(deep.cleanedBytes, 4))
        assertEquals(0, deep.cleanedBytes[20].toInt() and (0x20 or 0x08 or 0x04))
        assertFalse(BinaryHelpers.containsAscii(deep.cleanedBytes, "EXIF"))
        assertFalse(BinaryHelpers.containsAscii(deep.cleanedBytes, "XMP "))
        assertFalse(BinaryHelpers.containsAscii(deep.cleanedBytes, "C2PA"))
        assertFalse(BinaryHelpers.containsAscii(deep.cleanedBytes, "ICCP"))
        assertFalse(BinaryHelpers.containsAscii(deep.cleanedBytes, "EXTRA_TAIL"))
    }

    @Test
    fun gif_removesCommentAndXmpWhilePreservingNetscapeLoop() {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(1, 0, 1, 0, 0, 0, 0)) // logical screen descriptor (no GCT)
        // NETSCAPE2.0 loop extension (keep)
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 11))
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(3, 1, 0, 0, 0))
        // Comment extension (strip)
        out.write(byteArrayOf(0x21, 0xFE.toByte(), 5))
        out.write("hello".toByteArray(Charsets.US_ASCII))
        out.write(0)
        // XMP extension (strip)
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 11))
        out.write("XMP DataXMP".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(3, 65, 66, 67, 0))
        // Trailer
        out.write(0x3B)
        // Trailing garbage
        out.write("TAIL".toByteArray(Charsets.US_ASCII))

        val outcome = MetadataEngine.strip(out.toByteArray(), CleanMode.MATCH_ORIGINAL)
        assertEquals(ImageFormat.GIF, outcome.format)
        assertTrue(outcome.isVerifiedClean)
        assertTrue(BinaryHelpers.containsAscii(outcome.cleanedBytes, "NETSCAPE2.0"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "hello"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "XMP DataXMP"))
        assertFalse(BinaryHelpers.containsAscii(outcome.cleanedBytes, "TAIL"))
    }

    @Test
    fun selectiveKeep_preservesOnlyUncheckedBlocksAndUpdatesVp8xFlags() {
        // JPEG: keep APP1 (EXIF), remove APP11 (C2PA)
        val app1 = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + buildMinimalTiffLE("MyCamera", null, 6)
        val app11 = "JP\u0002\u0011jumbjumdc2pa Claude Anthropic".toByteArray(Charsets.ISO_8859_1)
        val jpg = buildJpeg(listOf(0xE1 to app1, 0xEB to app11), scanData = byteArrayOf(0x11, 0x22))
        val jpgInspect = MetadataEngine.inspect(jpg, CleanMode.DEEP_CLEAN)
        val exifKey = jpgInspect.findings.first { it.category == MetadataCategory.EXIF }.blockKey
        val jpgOut = MetadataEngine.strip(jpg, CleanMode.DEEP_CLEAN, setOf(exifKey))
        assertTrue(jpgOut.isVerifiedClean)
        assertTrue(BinaryHelpers.containsAscii(jpgOut.cleanedBytes, "MyCamera"))
        assertFalse(BinaryHelpers.containsAscii(jpgOut.cleanedBytes, "Claude"))
        // Since user chose to keep EXIF, orientation baking must be suppressed (returns 1)
        assertEquals(1, jpgOut.exifOrientation)

        // PNG: keep sBIT, remove caBX and trailing bytes
        val png = buildPng(
            listOf(
                "IHDR" to byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0),
                "sBIT" to byteArrayOf(8, 8, 8),
                "caBX" to "jumbjumdc2pa ChatGPT".toByteArray(StandardCharsets.ISO_8859_1),
                "IDAT" to byteArrayOf(1, 2, 3, 4),
                "IEND" to ByteArray(0)
            ),
            trailing = "TAIL".toByteArray(StandardCharsets.US_ASCII)
        )
        val pngInspect = MetadataEngine.inspect(png, CleanMode.DEEP_CLEAN)
        val sbitKey = pngInspect.findings.first { it.marker.contains("sBIT") }.blockKey
        val pngOut = MetadataEngine.strip(png, CleanMode.DEEP_CLEAN, setOf(sbitKey))
        assertTrue(pngOut.isVerifiedClean)
        assertTrue(BinaryHelpers.containsAscii(pngOut.cleanedBytes, "sBIT"))
        assertFalse(BinaryHelpers.containsAscii(pngOut.cleanedBytes, "caBX"))
        assertFalse(BinaryHelpers.containsAscii(pngOut.cleanedBytes, "TAIL"))

        // WebP: keep EXIF, remove XMP and ICCP — VP8X EXIF bit (0x08) must stay set!
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        val vp8x = ByteArray(10).apply { this[0] = (0x20 or 0x08 or 0x04).toByteArrayOrByte() }
        writeRiffChunk(body, "VP8X", vp8x)
        writeRiffChunk(body, "ICCP", "Display P3 ICC".toByteArray(Charsets.US_ASCII))
        writeRiffChunk(body, "VP8 ", byteArrayOf(1, 2, 3, 4))
        writeRiffChunk(body, "EXIF", ("Exif\u0000\u0000".toByteArray() + buildMinimalTiffLE("KeepMe", null, 1)))
        writeRiffChunk(body, "XMP ", "<xmp>drop</xmp>".toByteArray(Charsets.US_ASCII))
        val bodyBytes = body.toByteArray()
        val webp = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            BinaryHelpers.writeU32LE(this, bodyBytes.size.toLong())
            write(bodyBytes)
        }.toByteArray()

        val webpInspect = MetadataEngine.inspect(webp, CleanMode.DEEP_CLEAN)
        val webpExifKey = webpInspect.findings.first { it.category == MetadataCategory.EXIF }.blockKey
        val webpOut = MetadataEngine.strip(webp, CleanMode.DEEP_CLEAN, setOf(webpExifKey))
        assertTrue(webpOut.isVerifiedClean)
        assertTrue(BinaryHelpers.containsAscii(webpOut.cleanedBytes, "KeepMe"))
        assertFalse(BinaryHelpers.containsAscii(webpOut.cleanedBytes, "XMP "))
        assertFalse(BinaryHelpers.containsAscii(webpOut.cleanedBytes, "ICCP"))
        // VP8X flags byte at offset 20: only EXIF (0x08) should stay set
        assertEquals(0x08, webpOut.cleanedBytes[20].toInt() and (0x20 or 0x08 or 0x04))
    }

    private fun Int.toByteArrayOrByte(): Byte = this.toByte()

    // --- Test fixture builders ---

    private fun buildPng(chunks: List<Pair<String, ByteArray>>, trailing: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        for ((type, data) in chunks) {
            val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
            BinaryHelpers.writeU32BE(out, data.size.toLong())
            out.write(typeBytes)
            out.write(data)
            BinaryHelpers.writeU32BE(out, BinaryHelpers.crc32(typeBytes, data))
        }
        out.write(trailing)
        return out.toByteArray()
    }

    private fun buildJpeg(
        segments: List<Pair<Int, ByteArray>>,
        scanData: ByteArray,
        trailing: ByteArray = ByteArray(0)
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF)
        out.write(0xD8)
        for ((marker, payload) in segments) {
            out.write(0xFF)
            out.write(marker)
            val len = payload.size + 2
            out.write((len shr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(payload)
        }
        // Minimal SOS header + scan + EOI
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x00, 0x00))
        out.write(scanData)
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        out.write(trailing)
        return out.toByteArray()
    }

    private fun buildMinimalTiffLE(software: String, uniqueId: String?, orientation: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // Little-endian TIFF header
        out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00))
        BinaryHelpers.writeU32LE(out, 8) // IFD0 at offset 8

        val swBytes = (software + "\u0000").toByteArray(StandardCharsets.US_ASCII)
        val entryCount = if (uniqueId != null) 3 else 2
        val ifdSize = 2 + entryCount * 12 + 4
        val dataStart = 8 + ifdSize

        // Entry count
        out.write(entryCount and 0xFF)
        out.write((entryCount shr 8) and 0xFF)

        fun writeEntry(tag: Int, type: Int, count: Int, valueOrOffset: Int) {
            out.write(tag and 0xFF); out.write((tag shr 8) and 0xFF)
            out.write(type and 0xFF); out.write((type shr 8) and 0xFF)
            BinaryHelpers.writeU32LE(out, count.toLong())
            BinaryHelpers.writeU32LE(out, valueOrOffset.toLong())
        }

        // Orientation (0x0112, SHORT)
        writeEntry(0x0112, 3, 1, orientation)
        // Software (0x0131, ASCII)
        writeEntry(0x0131, 2, swBytes.size, dataStart)
        val uidOffset = dataStart + swBytes.size
        var exifIfdOffset = 0
        if (uniqueId != null) {
            exifIfdOffset = uidOffset + uniqueId.length + 1
            writeEntry(0x8769, 4, 1, exifIfdOffset)
        }
        // Next IFD = 0
        BinaryHelpers.writeU32LE(out, 0)

        out.write(swBytes)
        if (uniqueId != null) {
            val uidBytes = (uniqueId + "\u0000").toByteArray(StandardCharsets.US_ASCII)
            out.write(uidBytes)
            // ExifIFD with ImageUniqueID (0xA420)
            out.write(1); out.write(0)
            writeEntry(0xA420, 2, uidBytes.size, exifIfdOffset + 2 + 12 + 4)
            BinaryHelpers.writeU32LE(out, 0)
            out.write(uidBytes)
        }
        return out.toByteArray()
    }

    private fun writeRiffChunk(out: ByteArrayOutputStream, fourCC: String, payload: ByteArray) {
        out.write(fourCC.toByteArray(Charsets.US_ASCII))
        BinaryHelpers.writeU32LE(out, payload.size.toLong())
        out.write(payload)
        if ((payload.size and 1) == 1) out.write(0)
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val count = deflater.deflate(buf)
            out.write(buf, 0, count)
        }
        deflater.end()
        return out.toByteArray()
    }
}
