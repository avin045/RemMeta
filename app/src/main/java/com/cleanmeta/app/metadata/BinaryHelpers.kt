package com.cleanmeta.app.metadata

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * Pure-Kotlin binary parsing helpers for inspecting TIFF/EXIF IFDs, C2PA/JUMBF manifests,
 * ImageMagick-style "Raw profile type APP1" zTXt chunks, and PNG CRCs.
 */
object BinaryHelpers {

    fun u8(bytes: ByteArray, offset: Int): Int =
        if (offset in bytes.indices) bytes[offset].toInt() and 0xFF else 0

    fun u16BE(bytes: ByteArray, offset: Int): Int =
        if (offset + 1 < bytes.size && offset >= 0) {
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
        } else 0

    fun u16LE(bytes: ByteArray, offset: Int): Int =
        if (offset + 1 < bytes.size && offset >= 0) {
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        } else 0

    fun u32BE(bytes: ByteArray, offset: Int): Long =
        if (offset + 3 < bytes.size && offset >= 0) {
            ((bytes[offset].toLong() and 0xFF) shl 24) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
                (bytes[offset + 3].toLong() and 0xFF)
        } else 0L

    fun u32LE(bytes: ByteArray, offset: Int): Long =
        if (offset + 3 < bytes.size && offset >= 0) {
            (bytes[offset].toLong() and 0xFF) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFF) shl 24)
        } else 0L

    fun writeU32LE(out: ByteArrayOutputStream, value: Long) {
        out.write((value and 0xFF).toInt())
        out.write(((value shr 8) and 0xFF).toInt())
        out.write(((value shr 16) and 0xFF).toInt())
        out.write(((value shr 24) and 0xFF).toInt())
    }

    fun writeU32BE(out: ByteArrayOutputStream, value: Long) {
        out.write(((value shr 24) and 0xFF).toInt())
        out.write(((value shr 16) and 0xFF).toInt())
        out.write(((value shr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }

    fun ascii(bytes: ByteArray, offset: Int, length: Int): String {
        if (offset < 0 || length <= 0 || offset + length > bytes.size) return ""
        return String(bytes, offset, length, StandardCharsets.US_ASCII)
    }

    fun startsWith(bytes: ByteArray, prefix: ByteArray, offset: Int = 0): Boolean {
        if (offset < 0 || offset + prefix.size > bytes.size) return false
        for (i in prefix.indices) {
            if (bytes[offset + i] != prefix[i]) return false
        }
        return true
    }

    fun containsAscii(bytes: ByteArray, needle: String, start: Int = 0, end: Int = bytes.size): Boolean {
        val target = needle.toByteArray(StandardCharsets.US_ASCII)
        val limit = minOf(end, bytes.size) - target.size
        if (target.isEmpty() || limit < start) return false
        var i = start
        while (i <= limit) {
            var matched = true
            for (j in target.indices) {
                if (bytes[i + j] != target[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
            i++
        }
        return false
    }

    fun crc32(typeBytes: ByteArray, data: ByteArray): Long {
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        return crc.value
    }

    fun inflateSafe(compressed: ByteArray, maxOutputBytes: Int = 2 * 1024 * 1024): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished() && total < maxOutputBytes) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                val allowed = minOf(count, maxOutputBytes - total)
                if (allowed > 0) {
                    out.write(buf, 0, allowed)
                    total += allowed
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    fun deflateSafe(raw: ByteArray): ByteArray {
        val deflater = java.util.zip.Deflater()
        return try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count > 0) out.write(buf, 0, count)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /**
     * Decodes ImageMagick-style PNG "Raw profile type APP1" / "Raw profile type exif" hex payloads
     * (seen in gemini.png). Returns the inner raw binary segment bytes if valid.
     */
    fun decodeRawHexProfile(text: String): ByteArray? {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < 2) return null
        val hexBuilder = StringBuilder()
        for (line in lines) {
            // Skip header lines like "APP1" or "exif" or "5492"
            if (line.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } && line.length >= 8) {
                hexBuilder.append(line)
            }
        }
        val hex = hexBuilder.toString()
        if (hex.length < 12 || hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = hex[i * 2].digitToIntOrNull(16) ?: return null
            val lo = hex[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /**
     * Extracts human-readable field pairs from C2PA / JUMBF manifests (ChatGPT, Claude, Firefly, etc.).
     */
    fun parseC2paFields(payload: ByteArray): List<Pair<String, String>> {
        val fields = linkedMapOf<String, String>()
        val text = String(payload, StandardCharsets.ISO_8859_1)

        fun putIfFound(label: String, value: String) {
            val clean = value.replace(Regex("[\\x00-\\x1F\\x7F]+"), " ").trim()
            if (clean.isNotEmpty() && !fields.containsKey(label)) {
                fields[label] = if (clean.length > 84) clean.take(81) + "…" else clean
            }
        }

        if (containsAscii(payload, "jumb")) putIfFound("Name", "jumbf manifest")
        if (containsAscii(payload, "c2pa")) putIfFound("JUMDLabel", "c2pa")
        if (containsAscii(payload, "jumdc2pa") || containsAscii(payload, "c2pa")) {
            putIfFound("JUMDType", "(c2pa)-0011-0010-800000aa00389b71")
        }

        // Well-known AI agent & generator markers from ChatGPT, Claude, Gemini, Firefly, etc.
        val knownGenerators = listOf(
            "OpenAI Media Service API",
            "Anthropic Files",
            "Adobe Firefly",
            "Google LLC",
            "Google C2PA",
            "Microsoft Designer",
            "ChatGPT",
            "gpt-image",
            "Claude",
            "Gemini",
            "SynthID",
            "Midjourney",
            "DALL-E",
            "c2pa-rs"
        )
        val detectedAgents = knownGenerators.filter { text.contains(it, ignoreCase = true) }
        if (detectedAgents.isNotEmpty()) {
            putIfFound("Claim_Generator / Agent", detectedAgents.distinct().joinToString(", "))
        }

        // Extract specific structured values with safe regex matching
        val patterns = listOf(
            "InstanceID" to Regex("xmp:iid:[0-9a-fA-F\\-]{8,64}"),
            "Signature" to Regex("self#jumbf=/c2pa/urn:c2pa:[0-9a-fA-F\\-]{8,64}(?:/c2pa\\.signature)?"),
            "Algorithm" to Regex("\\b(sha256|sha384|sha512|es256|ps256)\\b"),
            "DigitalSourceType" to Regex("https?://cv\\.iptc\\.org/newscodes/digitalsourcetype/[A-Za-z0-9_]+"),
            "Action" to Regex("c2pa\\.(created|converted|opened|edited|watermarked\\.unbound|published|resized|cropped)"),
            "AnthropicAction" to Regex("com\\.anthropic\\.claude\\.[a-z0-9_]+"),
            "Relationship" to Regex("\\b(parentOf|componentOf|inputTo)\\b"),
            "Format" to Regex("image/(jpeg|png|webp|gif|heic|avif)"),
            "C2PAIconType" to Regex("image/svg\\+xml"),
            "SpecVersion" to Regex("2\\.[0-9]+\\.[0-9]+"),
            "ClaimDescription" to Regex("Claude provided this file[^\\x00-\\x1F]{0,120}")
        )
        for ((key, regex) in patterns) {
            val match = regex.find(text)?.value
            if (match != null) putIfFound(key, match)
        }

        // Count common assertion / provenance keys present in binary CBOR payload
        val cborMarkers = listOf(
            "c2pa.assertions/c2pa.actions.v2" to "Created_AssertionsUrl (actions.v2)",
            "c2pa.assertions/c2pa.hash.data" to "Created_AssertionsUrl (hash.data)",
            "c2pa.assertions/c2pa.ingredient.v3" to "Created_AssertionsUrl (ingredient.v3)",
            "c2pa.assertions/c2pa.icon" to "Created_AssertionsUrl (icon)",
            "org.contentauth.c2pa_rs" to "Claim_Generator_InfoOrgContentauthC2Pa_Rs",
            "com.anthropic.origin-confidence" to "ActionsParametersComAnthropicOrigin-Confidence",
            "sigTst" to "Item1SigTst2TstTokensVal",
            "rVals" to "Item1RValsOcspVals",
            "ocspVals" to "Item1RValsOcspVals",
            "exclusions" to "ExclusionsStart / ExclusionsLength",
            "salt" to "C2PA Salt / Hash Data"
        )
        for ((needle, label) in cborMarkers) {
            if (text.contains(needle, ignoreCase = true)) {
                putIfFound(label, "Present (removed)")
            }
        }

        if (fields.isEmpty()) {
            putIfFound("Manifest", "Binary JUMBF / C2PA box (${payload.size} bytes)")
        }

        return fields.entries.map { it.key to it.value }
    }

    /**
     * Parses EXIF TIFF header and IFD0 / ExifIFD / InteropIFD / IFD1 tags without Android dependencies.
     * Input `tiff` starts directly at "II" or "MM".
     */
    fun parseExifTiff(tiff: ByteArray, offset: Int = 0): ExifParseResult {
        if (offset + 8 > tiff.size) return ExifParseResult(1, emptyList())
        val isLE = when {
            tiff[offset] == 'I'.code.toByte() && tiff[offset + 1] == 'I'.code.toByte() -> true
            tiff[offset] == 'M'.code.toByte() && tiff[offset + 1] == 'M'.code.toByte() -> false
            else -> return ExifParseResult(1, emptyList())
        }

        fun r16(pos: Int): Int = if (isLE) u16LE(tiff, pos) else u16BE(tiff, pos)
        fun r32(pos: Int): Long = if (isLE) u32LE(tiff, pos) else u32BE(tiff, pos)

        if (r16(offset + 2) != 0x002A) return ExifParseResult(1, emptyList())

        val fields = mutableListOf<Pair<String, String>>()
        fields.add("ExifByteOrder" to if (isLE) "Little-endian (Intel, II)" else "Big-endian (Motorola, MM)")
        var orientation = 1

        val visitedIfds = mutableSetOf<Int>()

        fun readAsciiValue(valueOffset: Int, count: Int): String {
            if (count <= 0 || valueOffset < 0 || valueOffset + count > tiff.size) return ""
            val end = (valueOffset until valueOffset + count).firstOrNull { tiff[it].toInt() == 0 }
                ?: (valueOffset + count)
            val s = String(tiff, valueOffset, (end - valueOffset).coerceAtLeast(0), StandardCharsets.UTF_8).trim()
            return if (s.length > 64) s.take(61) + "…" else s
        }

        fun parseIfd(relOffset: Long, label: String) {
            if (relOffset <= 0L || relOffset > tiff.size.toLong() - offset - 2L) return
            val ifdPos = offset + relOffset.toInt()
            if (!visitedIfds.add(ifdPos)) return
            val count = r16(ifdPos)
            if (count <= 0 || count > 200) return

            for (i in 0 until count) {
                val entryPos = ifdPos + 2 + i * 12
                if (entryPos + 12 > tiff.size) break
                val tag = r16(entryPos)
                val type = r16(entryPos + 2)
                val num = r32(entryPos + 4).toInt()
                val valueFieldPos = entryPos + 8
                val typeSize = when (type) {
                    1, 2, 6, 7 -> 1
                    3, 8 -> 2
                    4, 9, 11 -> 4
                    5, 10, 12 -> 8
                    else -> 0
                }
                val totalSize = typeSize.toLong() * num.toLong()
                val valPos = if (totalSize in 1..4) valueFieldPos else (offset + r32(valueFieldPos).toInt())

                fun readShort(): Int = r16(if (totalSize in 1..4) valueFieldPos else valPos)
                fun readLong(): Long = if (type == 3) readShort().toLong() else r32(valueFieldPos)
                fun readRational(): String {
                    if (valPos < 0 || valPos + 8 > tiff.size) return "?"
                    val n = r32(valPos)
                    val d = r32(valPos + 4)
                    return if (d == 0L) "$n" else if (n % d == 0L) "${n / d}" else "${n}/${d}"
                }

                when (tag) {
                    0x010F -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("Make" to it) }
                    0x0110 -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("Model" to it) }
                    0x0112 -> {
                        val o = readShort()
                        if (label == "IFD0" && o in 1..8) orientation = o
                        fields.add("Orientation" to orientationLabel(o))
                    }
                    0x011A -> fields.add("XResolution" to readRational())
                    0x011B -> fields.add("YResolution" to readRational())
                    0x0128 -> fields.add("ResolutionUnit" to resolutionUnitLabel(readShort()))
                    0x0131 -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("Software" to it) }
                    0x0132 -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("DateTime" to it) }
                    0x013B -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("Artist" to it) }
                    0x8298 -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("Copyright" to it) }
                    0x9000 -> if (valPos in tiff.indices) fields.add("ExifVersion" to ascii(tiff, valPos, minOf(num, 4)))
                    0x9003 -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("DateTimeOriginal" to it) }
                    0x9208 -> fields.add("LightSource" to lightSourceLabel(readShort()))
                    0x927C -> fields.add("MakerNote" to "Binary data ($num bytes)")
                    0x9286 -> fields.add("UserComment" to "($num bytes)")
                    0xA002 -> fields.add("ExifImageWidth" to readLong().toString())
                    0xA003 -> fields.add("ExifImageHeight" to readLong().toString())
                    0xA420 -> readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("ImageUniqueID" to it) }
                    0x0001 -> if (label == "InteropIFD") readAsciiValue(valPos, num).takeIf { it.isNotEmpty() }?.let { fields.add("InteropIndex" to it) }
                    0x0002 -> if (label == "InteropIFD") fields.add("InteropVersion" to ascii(tiff, valPos, minOf(num, 4)))
                    0x0201 -> if (label == "IFD1") fields.add("ThumbnailOffset" to readLong().toString())
                    0x0202 -> if (label == "IFD1") {
                        fields.add("ThumbnailLength" to readLong().toString())
                        fields.add("ThumbnailImage" to "Embedded thumbnail (${readLong()} bytes)")
                    }
                    0x8769 -> parseIfd(r32(valueFieldPos), "ExifIFD")
                    0x8825 -> fields.add("GPSInfo" to "GPS coordinates & location tags")
                    0xA005 -> parseIfd(r32(valueFieldPos), "InteropIFD")
                }
            }

            // Follow next IFD pointer (IFD1 usually holds embedded thumbnail)
            val nextIfdPos = ifdPos + 2 + count * 12
            if (label == "IFD0" && nextIfdPos + 4 <= tiff.size) {
                val nextIfd = r32(nextIfdPos)
                if (nextIfd > 0L) parseIfd(nextIfd, "IFD1")
            }
        }

        val firstIfd = r32(offset + 4)
        parseIfd(firstIfd, "IFD0")

        return ExifParseResult(orientation, fields.distinctBy { it.first })
    }

    /**
     * Parses a quick summary of ICC profile metadata tags (ProfileCMMType, ProfileDescription, etc.).
     */
    fun parseIccFields(icc: ByteArray): List<Pair<String, String>> {
        val fields = mutableListOf<Pair<String, String>>()
        if (icc.size >= 128) {
            val cmm = ascii(icc, 4, 4).trim()
            if (cmm.isNotEmpty()) fields.add("ProfileCMMType" to cmm)
            val major = u8(icc, 8)
            val minor = (u8(icc, 9) shr 4) and 0x0F
            val bugfix = u8(icc, 9) and 0x0F
            fields.add("ProfileVersion" to "$major.$minor.$bugfix")
            val deviceClass = ascii(icc, 12, 4).trim()
            if (deviceClass.isNotEmpty()) fields.add("ProfileClass" to deviceClass)
            val colorSpace = ascii(icc, 16, 4).trim()
            if (colorSpace.isNotEmpty()) fields.add("ColorSpaceData" to colorSpace)
            val platform = ascii(icc, 40, 4).trim()
            if (platform.isNotEmpty()) fields.add("PrimaryPlatform" to platform)
            val manufacturer = ascii(icc, 48, 4).trim()
            if (manufacturer.isNotEmpty() && manufacturer.any { it != '\u0000' }) {
                fields.add("DeviceManufacturer" to manufacturer)
            }
            val creator = ascii(icc, 80, 4).trim()
            if (creator.isNotEmpty() && creator.any { it != '\u0000' }) {
                fields.add("ProfileCreator" to creator)
            }
        }
        if (containsAscii(icc, "Display P3")) fields.add("ProfileDescription" to "Display P3")
        else if (containsAscii(icc, "sRGB")) fields.add("ProfileDescription" to "sRGB")
        if (containsAscii(icc, "Apple")) fields.add("ProfileCopyright" to "Apple ICC metadata")
        return fields.distinctBy { it.first }
    }

    private fun orientationLabel(value: Int): String = when (value) {
        0 -> "Unknown (0)"
        1 -> "Horizontal (normal)"
        2 -> "Mirror horizontal"
        3 -> "Rotate 180"
        4 -> "Mirror vertical"
        5 -> "Mirror horizontal & rotate 270 CW"
        6 -> "Rotate 90 CW"
        7 -> "Mirror horizontal & rotate 90 CW"
        8 -> "Rotate 270 CW"
        else -> "Unknown ($value)"
    }

    private fun resolutionUnitLabel(value: Int): String = when (value) {
        1 -> "None"
        2 -> "inches"
        3 -> "cm"
        else -> "Unknown ($value)"
    }

    private fun lightSourceLabel(value: Int): String = when (value) {
        0 -> "Unknown"
        1 -> "Daylight"
        2 -> "Fluorescent"
        3 -> "Tungsten"
        4 -> "Flash"
        else -> "Code $value"
    }

    data class ExifParseResult(
        val orientation: Int,
        val fields: List<Pair<String, String>>
    )
}
