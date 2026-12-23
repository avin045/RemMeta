package com.cleanmeta.app.metadata

enum class CleanMode(val label: String, val shortDescription: String) {
    MATCH_ORIGINAL(
        label = "Match Original",
        shortDescription = "Strips all AI/C2PA, EXIF, XMP, IPTC, Picasa, thumbnails, comments & trailing bytes. Preserves color profile."
    ),
    DEEP_CLEAN(
        label = "Deep Clean",
        shortDescription = "Strips everything above plus ICC color profiles, gamma, chromaticity, and sRGB chunks (zero metadata)."
    )
}

enum class ImageFormat(val displayName: String, val extension: String, val mimeType: String) {
    JPEG("JPG", "jpg", "image/jpeg"),
    PNG("PNG", "png", "image/png"),
    WEBP("WEBP", "webp", "image/webp"),
    GIF("GIF", "gif", "image/gif"),
    OTHER("IMG", "jpg", "image/jpeg")
}

enum class MetadataCategory(val title: String) {
    C2PA_JUMBF("C2PA / AI Provenance (JUMBF)"),
    EXIF("EXIF & Camera / App Data"),
    XMP("XMP Metadata"),
    IPTC_PHOTOSHOP("IPTC / Photoshop"),
    TEXT_CHUNK("Text / Raw Profile Chunks"),
    ICC_PROFILE("ICC Color Profile"),
    RESOLUTION_BITS("Resolution / Bit Hints"),
    COMMENT("Comments"),
    OTHER_ANCILLARY("Other Ancillary Data"),
    TRAILING_DATA("Hidden Trailing Data")
}

data class MetadataFinding(
    val category: MetadataCategory,
    val marker: String,
    val sizeBytes: Int,
    val fields: List<Pair<String, String>>,
    val removed: Boolean,
    val blockKey: String = ""
)

data class StripOutcome(
    val format: ImageFormat,
    val cleanedBytes: ByteArray,
    val originalSizeBytes: Int,
    val cleanedSizeBytes: Int,
    val findings: List<MetadataFinding>,
    val remainingFindings: List<MetadataFinding>,
    val exifOrientation: Int = 1,
    val lossless: Boolean = true,
    val methodLabel: String = "Lossless Binary"
) {
    val bytesRemoved: Int
        get() = (originalSizeBytes - cleanedSizeBytes).coerceAtLeast(0)

    val removedCount: Int
        get() = findings.count { it.removed }

    val removedFieldCount: Int
        get() = findings.filter { it.removed }.sumOf { it.fields.size.coerceAtLeast(1) }

    val keptCount: Int
        get() = findings.count { !it.removed }

    val isVerifiedClean: Boolean
        get() {
            val expectedKept = findings.filter { !it.removed }
                .groupingBy { it.marker to it.sizeBytes }
                .eachCount()
                .toMutableMap()
            return remainingFindings.all { rem ->
                val key = rem.marker to rem.sizeBytes
                val remainingAllowed = expectedKept[key] ?: 0
                if (remainingAllowed > 0) {
                    expectedKept[key] = remainingAllowed - 1
                    true
                } else {
                    !rem.removed && rem.category !in setOf(
                        MetadataCategory.C2PA_JUMBF,
                        MetadataCategory.EXIF,
                        MetadataCategory.XMP,
                        MetadataCategory.IPTC_PHOTOSHOP,
                        MetadataCategory.TEXT_CHUNK,
                        MetadataCategory.COMMENT,
                        MetadataCategory.TRAILING_DATA
                    )
                }
            }
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StripOutcome) return false
        return format == other.format &&
            cleanedBytes.contentEquals(other.cleanedBytes) &&
            originalSizeBytes == other.originalSizeBytes &&
            cleanedSizeBytes == other.cleanedSizeBytes &&
            findings == other.findings &&
            remainingFindings == other.remainingFindings &&
            exifOrientation == other.exifOrientation &&
            lossless == other.lossless &&
            methodLabel == other.methodLabel
    }

    override fun hashCode(): Int {
        var result = format.hashCode()
        result = 31 * result + cleanedBytes.contentHashCode()
        result = 31 * result + originalSizeBytes
        result = 31 * result + cleanedSizeBytes
        result = 31 * result + findings.hashCode()
        result = 31 * result + remainingFindings.hashCode()
        result = 31 * result + exifOrientation
        result = 31 * result + lossless.hashCode()
        result = 31 * result + methodLabel.hashCode()
        return result
    }
}
