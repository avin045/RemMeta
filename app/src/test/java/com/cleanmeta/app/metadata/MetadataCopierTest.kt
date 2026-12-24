package com.cleanmeta.app.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class MetadataCopierTest {

    @Test
    fun jpegToJpeg_copiesOnlyCheckedBlocksAndClearsOldTargetMeta() {
        val srcApp1 = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + buildMinimalTiffLE("SourceCam")
        val srcApp11 = "JP\u0002\u0011\u0000\u0000\u0000\u0001jumbjumdc2pa Claude".toByteArray(Charsets.ISO_8859_1)
        val srcJpg = buildJpeg(listOf(0xE1 to srcApp1, 0xEB to srcApp11), byteArrayOf(1, 2))

        val tgtOldApp1 = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + buildMinimalTiffLE("OldTargetCam")
        val tgtJpg = buildJpeg(listOf(0xE1 to tgtOldApp1), byteArrayOf(3, 4))

        val (fmt, blocks) = MetadataCopier.extract(srcJpg)
        assertEquals(ImageFormat.JPEG, fmt)
        assertEquals(2, blocks.size)

        val onlyExif = blocks.filter { it.category == MetadataCategory.EXIF }
        val result = MetadataCopier.copy(tgtJpg, onlyExif, clearTargetFirst = true)

        assertEquals(ImageFormat.JPEG, result.targetFormat)
        assertEquals(1, result.copiedBlocks.size)
        assertTrue(result.skippedBlocks.isEmpty())
        assertTrue(BinaryHelpers.containsAscii(result.outputBytes, "SourceCam"))
        assertFalse(BinaryHelpers.containsAscii(result.outputBytes, "Claude"))
        assertFalse(BinaryHelpers.containsAscii(result.outputBytes, "OldTargetCam"))
    }

    @Test
    fun pngToJpeg_copiesCaBxAndZtxtRawExifCrossFormat() {
        val tiff = buildMinimalTiffLE("Picasa")
        val rawProfile = buildString {
            append("\nAPP1\n${tiff.size + 6}\n")
            val exif = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
            exif.forEach { append(String.format("%02x", it.toInt() and 0xFF)) }
            append("\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)
        val ztxtPayload = ByteArrayOutputStream().apply {
            write("Raw profile type APP1".toByteArray(StandardCharsets.ISO_8859_1))
            write(0); write(0)
            write(BinaryHelpers.deflateSafe(rawProfile))
        }.toByteArray()

        val srcPng = buildPng(
            listOf(
                "IHDR" to byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0),
                "caBX" to "jumbjumdc2pa ChatGPT OpenAI".toByteArray(StandardCharsets.ISO_8859_1),
                "zTXt" to ztxtPayload,
                "IDAT" to byteArrayOf(1, 2, 3, 4),
                "IEND" to ByteArray(0)
            )
        )
        val tgtJpg = buildJpeg(listOf(0xE0 to "JFIF\u0000\u0001\u0001\u0000\u0000\u0001\u0000\u0001\u0000\u0000".toByteArray(Charsets.ISO_8859_1)), byteArrayOf(5, 6))

        val (_, blocks) = MetadataCopier.extract(srcPng)
        val out = MetadataCopier.copy(tgtJpg, blocks, clearTargetFirst = true)

        assertEquals(2, out.copiedBlocks.size)
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "ChatGPT"))
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "Picasa"))
        assertTrue(out.resultingFindings.any { it.category == MetadataCategory.C2PA_JUMBF })
        assertTrue(out.resultingFindings.any { it.category == MetadataCategory.EXIF })
    }

    @Test
    fun jpegToPng_copiesExifIccAndXmpIntoValidChunks() {
        val app1Exif = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + buildMinimalTiffLE("Android Gallery")
        val app1Xmp = "http://ns.adobe.com/xap/1.0/\u0000<xmp:CreatorTool>RemMeta</xmp:CreatorTool>".toByteArray(Charsets.UTF_8)
        val app2Icc = ByteArray(160).apply {
            val h = "ICC_PROFILE\u0000\u0001\u0001".toByteArray(Charsets.US_ASCII)
            System.arraycopy(h, 0, this, 0, h.size)
            val d = "Display P3".toByteArray(Charsets.US_ASCII)
            System.arraycopy(d, 0, this, 128, d.size)
        }
        val srcJpg = buildJpeg(listOf(0xE1 to app1Exif, 0xE1 to app1Xmp, 0xE2 to app2Icc), byteArrayOf(1, 2))
        val tgtPng = buildPng(
            listOf(
                "IHDR" to byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 2, 0, 0, 0),
                "IDAT" to byteArrayOf(1, 2, 3, 4),
                "IEND" to ByteArray(0)
            )
        )

        val (_, blocks) = MetadataCopier.extract(srcJpg)
        val out = MetadataCopier.copy(tgtPng, blocks, clearTargetFirst = true)

        assertEquals(3, out.copiedBlocks.size)
        assertTrue(out.resultingFindings.any { it.marker == "PNG eXIf" })
        assertTrue(out.resultingFindings.any { it.category == MetadataCategory.XMP })
        assertTrue(out.resultingFindings.any { it.marker.contains("iCCP") })
    }

    @Test
    fun jpegToWebp_synthesizesVp8xChunkAndSetsFlags() {
        val app1Exif = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + buildMinimalTiffLE("Pixel9")
        val srcJpg = buildJpeg(listOf(0xE1 to app1Exif), byteArrayOf(1, 2))

        // Bare VP8L WebP without VP8X header (10x20 image)
        val wMinus1 = 9
        val hMinus1 = 19
        val vp8lPayload = byteArrayOf(
            0x2F,
            (wMinus1 and 0xFF).toByte(),
            (((wMinus1 shr 8) and 0x3F) or ((hMinus1 and 0x03) shl 6)).toByte(),
            ((hMinus1 shr 2) and 0xFF).toByte(),
            ((hMinus1 shr 10) and 0x0F).toByte()
        )
        val body = ByteArrayOutputStream().apply {
            write("WEBP".toByteArray(Charsets.US_ASCII))
            write("VP8L".toByteArray(Charsets.US_ASCII))
            BinaryHelpers.writeU32LE(this, vp8lPayload.size.toLong())
            write(vp8lPayload)
            if ((vp8lPayload.size and 1) == 1) write(0)
        }.toByteArray()
        val tgtWebp = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray(Charsets.US_ASCII))
            BinaryHelpers.writeU32LE(this, body.size.toLong())
            write(body)
        }.toByteArray()

        val (_, blocks) = MetadataCopier.extract(srcJpg)
        val out = MetadataCopier.copy(tgtWebp, blocks, clearTargetFirst = true)

        assertEquals(1, out.copiedBlocks.size)
        assertEquals(out.outputBytes.size.toLong() - 8L, BinaryHelpers.u32LE(out.outputBytes, 4))
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "VP8X"))
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "EXIF"))
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "Pixel9"))
        // VP8X EXIF flag (0x08) must be set at offset 20
        assertEquals(0x08, out.outputBytes[20].toInt() and 0x08)
    }

    @Test
    fun jpegToGif_copiesCommentAndReportsUnsupportedExifAsSkipped() {
        val srcJpg = buildJpeg(
            listOf(
                0xE1 to ("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + buildMinimalTiffLE("Cam")),
                0xFE to "Hello GIF".toByteArray(Charsets.UTF_8)
            ),
            byteArrayOf(1, 2)
        )
        val tgtGif = ByteArrayOutputStream().apply {
            write("GIF89a".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf(1, 0, 1, 0, 0, 0, 0))
            write(0x3B)
        }.toByteArray()

        val (_, blocks) = MetadataCopier.extract(srcJpg)
        val out = MetadataCopier.copy(tgtGif, blocks, clearTargetFirst = true)

        assertEquals(1, out.copiedBlocks.size)
        assertEquals(1, out.skippedBlocks.size)
        assertEquals(MetadataCategory.COMMENT, out.copiedBlocks.first().category)
        assertEquals(MetadataCategory.EXIF, out.skippedBlocks.first().first.category)
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "Hello GIF"))
    }

    @Test
    fun mergeMode_keepsExistingTargetMetadataWhenClearTargetFirstIsFalse() {
        val srcJpg = buildJpeg(listOf(0xFE to "CopiedNote".toByteArray(Charsets.UTF_8)), byteArrayOf(1, 2))
        val tgtJpg = buildJpeg(listOf(0xE1 to ("Exif\u0000\u0000".toByteArray() + buildMinimalTiffLE("TargetCam"))), byteArrayOf(3, 4))

        val (_, blocks) = MetadataCopier.extract(srcJpg)
        val out = MetadataCopier.copy(tgtJpg, blocks, clearTargetFirst = false)

        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "CopiedNote"))
        assertTrue(BinaryHelpers.containsAscii(out.outputBytes, "TargetCam"))
    }

    // --- Test fixtures ---

    private fun buildPng(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        for ((type, data) in chunks) {
            val tb = type.toByteArray(StandardCharsets.US_ASCII)
            BinaryHelpers.writeU32BE(out, data.size.toLong())
            out.write(tb)
            out.write(data)
            BinaryHelpers.writeU32BE(out, BinaryHelpers.crc32(tb, data))
        }
        return out.toByteArray()
    }

    private fun buildJpeg(segments: List<Pair<Int, ByteArray>>, scanData: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xD8)
        for ((marker, payload) in segments) {
            out.write(0xFF); out.write(marker)
            val len = payload.size + 2
            out.write((len shr 8) and 0xFF); out.write(len and 0xFF)
            out.write(payload)
        }
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x04, 0x00, 0x00))
        out.write(scanData)
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun buildMinimalTiffLE(software: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00))
        BinaryHelpers.writeU32LE(out, 8)
        val sw = (software + "\u0000").toByteArray(StandardCharsets.US_ASCII)
        out.write(1); out.write(0)
        // Software tag 0x0131, ASCII (2)
        out.write(0x31); out.write(0x01)
        out.write(0x02); out.write(0x00)
        BinaryHelpers.writeU32LE(out, sw.size.toLong())
        BinaryHelpers.writeU32LE(out, 26)
        BinaryHelpers.writeU32LE(out, 0)
        out.write(sw)
        return out.toByteArray()
    }
}
