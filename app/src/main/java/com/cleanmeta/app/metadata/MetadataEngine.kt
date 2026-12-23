package com.cleanmeta.app.metadata

/**
 * Unified pure-Kotlin metadata detection, stripping, and post-clean verification engine.
 * Always identifies image formats by magic bytes rather than file extension.
 */
object MetadataEngine {

    fun detectFormat(bytes: ByteArray): ImageFormat = when {
        JpegMetadataStripper.isJpeg(bytes) -> ImageFormat.JPEG
        PngMetadataStripper.isPng(bytes) -> ImageFormat.PNG
        WebpMetadataStripper.isWebp(bytes) -> ImageFormat.WEBP
        GifMetadataStripper.isGif(bytes) -> ImageFormat.GIF
        else -> ImageFormat.OTHER
    }

    /**
     * Strips metadata losslessly for JPEG, PNG, WebP, and GIF (respecting any blockKeys the user
     * unchecked to keep), then re-scans the cleaned output to verify no unintended metadata remains.
     */
    fun strip(input: ByteArray, mode: CleanMode, keptBlockKeys: Set<String> = emptySet()): StripOutcome {
        val format = detectFormat(input)
        val firstPass = when (format) {
            ImageFormat.JPEG -> JpegMetadataStripper.strip(input, mode, keptBlockKeys)
            ImageFormat.PNG -> PngMetadataStripper.strip(input, mode, keptBlockKeys)
            ImageFormat.WEBP -> WebpMetadataStripper.strip(input, mode, keptBlockKeys)
            ImageFormat.GIF -> GifMetadataStripper.strip(input, keptBlockKeys)
            ImageFormat.OTHER -> StripOutcome(
                format = ImageFormat.OTHER,
                cleanedBytes = input,
                originalSizeBytes = input.size,
                cleanedSizeBytes = input.size,
                findings = emptyList(),
                remainingFindings = emptyList(),
                lossless = false,
                methodLabel = "Needs Re-encode"
            )
        }

        // Re-scan the output bytes to verify cleanliness independently
        val remaining = if (format != ImageFormat.OTHER && firstPass.cleanedBytes !== input) {
            val verifyPass = when (format) {
                ImageFormat.JPEG -> JpegMetadataStripper.strip(firstPass.cleanedBytes, mode)
                ImageFormat.PNG -> PngMetadataStripper.strip(firstPass.cleanedBytes, mode)
                ImageFormat.WEBP -> WebpMetadataStripper.strip(firstPass.cleanedBytes, mode)
                ImageFormat.GIF -> GifMetadataStripper.strip(firstPass.cleanedBytes)
                ImageFormat.OTHER -> firstPass
            }
            verifyPass.findings
        } else {
            emptyList()
        }

        return firstPass.copy(remainingFindings = remaining)
    }

    /**
     * Inspects metadata without saving output, useful for instant badge previews after selection.
     */
    fun inspect(input: ByteArray, mode: CleanMode, keptBlockKeys: Set<String> = emptySet()): StripOutcome {
        val format = detectFormat(input)
        return when (format) {
            ImageFormat.JPEG -> JpegMetadataStripper.strip(input, mode, keptBlockKeys)
            ImageFormat.PNG -> PngMetadataStripper.strip(input, mode, keptBlockKeys)
            ImageFormat.WEBP -> WebpMetadataStripper.strip(input, mode, keptBlockKeys)
            ImageFormat.GIF -> GifMetadataStripper.strip(input, keptBlockKeys)
            ImageFormat.OTHER -> StripOutcome(
                format = ImageFormat.OTHER,
                cleanedBytes = ByteArray(0),
                originalSizeBytes = input.size,
                cleanedSizeBytes = input.size,
                findings = emptyList(),
                remainingFindings = emptyList(),
                lossless = false,
                methodLabel = "Re-encode Fallback"
            )
        }
    }

    /**
     * Updates which findings will be removed vs kept when the user toggles clean mode or individual
     * checkboxes, without re-reading image bytes from disk.
     */
    fun reclassifyForMode(
        findings: List<MetadataFinding>,
        mode: CleanMode,
        keptBlockKeys: Set<String> = emptySet()
    ): List<MetadataFinding> {
        return findings.map { finding ->
            val removeByMode = if (finding.category == MetadataCategory.ICC_PROFILE) {
                mode == CleanMode.DEEP_CLEAN
            } else {
                true
            }
            finding.copy(removed = removeByMode && finding.blockKey !in keptBlockKeys)
        }
    }
}
