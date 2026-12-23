# Metadata Reference & Removal Specification

RemMeta parses image container formats directly in pure Kotlin (without relying on lossy bitmap re-encoding) and identifies every image by **magic bytes** rather than filename extension.

This document lists the exact metadata structures, markers, chunks, and fields detected, displayed in **`VIEW META`**, and selectively removed or preserved by RemMeta.

---

## 1. AI Provenance & C2PA / JUMBF Manifests

### ChatGPT / OpenAI (PNG `caBX` Chunk)
Modern OpenAI / ChatGPT PNG exports embed a **C2PA JUMBF manifest** inside a private ancillary PNG chunk named **`caBX`** (immediately following `IHDR`).

- **Detected Marker:** `PNG caBX (C2PA / JUMBF)` (or `jUMb`)
- **Fields Parsed & Removed:**
  - Manifest & box identifiers: `Name` (`jumbf manifest`), `JUMDLabel` (`c2pa`), `JUMDType` (`(c2pa)-0011-0010-800000aa00389b71`), `Title`
  - Hashing & padding: `Alg` (`sha256`), `Pad`, `Hash`, `Item0`–`Item3`, `Item1Pad`, `Item1RValsOcspVals`, `Item1SigTst2TstTokensVal`, `ExclusionsStart`, `ExclusionsLength`, `C2PAHashDataSalt`, `C2PAActionsV2Salt`, `C2PAIconSalt`
  - Generator & AI agent tags: `Claim_Generator_InfoName` (`OpenAI Media Service API`), `Claim_Generator_InfoIconUrl`, `Claim_Generator_InfoIconHash`, `Claim_Generator_InfoSpecVersion`, `Claim_Generator_InfoOrgContentauthC2Pa_Rs`, `ActionsSoftwareAgentName` (`ChatGPT`), `ActionsSoftwareAgentVersion` (`gpt-image`)
  - Actions & provenance: `ActionsAction` (`c2pa.created`, `c2pa.converted`, `c2pa.watermarked.unbound`), `ActionsWhen`, `ActionsDigitalSourceType` (`trainedAlgorithmicMedia`), `AllActionsIncluded`, `Created_AssertionsUrl`, `Created_AssertionsHash`, `InstanceID` (`xmp:iid:...`), `Signature` (`self#jumbf=/c2pa/...`), `C2PAIconData`, `C2PAIconType` (`image/svg+xml`)

### Claude / Anthropic (JPEG `APP11` Marker)
Anthropic / Claude JPEG exports embed a **JUMBF/C2PA manifest** inside JPEG **`APP11` (`0xFFEB`)** starting with `JP` + `jumb` / `c2pa`.

- **Detected Marker:** `APP11 (JUMBF / C2PA)`
- **Fields Parsed & Removed:**
  - `Name`, `Format` (`image/jpeg`), `JUMDLabel` (`c2pa`), `JUMDType`, `Alg`, `Pad`, `Hash`, `Item0`–`Item3`, `Item1Pad`
  - `Relationship` (`parentOf`), `ActionsAction` (`c2pa.opened`, `com.anthropic.claude.provided`), `ActionsDescription`, `ActionsSoftwareAgentName` (`Claude`)
  - `ActionsParametersIngredientsUrl`, `ActionsParametersIngredientsHash`, `ActionsParametersComAnthropicOrigin-Confidence`
  - `Claim_Generator_InfoName` (`Anthropic Files`), `Claim_Generator_InfoVersion`, `Claim_Generator_InfoSpecVersion`
  - `C2PAIngredientV3Salt`, `C2PAHashDataSalt`, `C2PAActionsV2Salt`, `ExclusionsStart`, `ExclusionsLength`, `AllActionsIncluded`
  - `Created_AssertionsUrl`, `Created_AssertionsHash`, `InstanceID`, `Signature`

### Gemini / Picasa / ImageMagick Raw Profiles (PNG `zTXt`, `sBIT`, `eXIf`)
Some Gemini and edited PNG files store a zlib-compressed hex-encoded `APP1` EXIF block inside a PNG **`zTXt`** chunk titled **`Raw profile type APP1`**, alongside `sBIT` and ancillary hints.

- **Detected Markers:** `PNG zTXt (Raw profile type APP1)`, `PNG sBIT`, `PNG eXIf`, `PNG tEXt`, `PNG iTXt`, `PNG tIME`, `PNG pHYs`
- **How RemMeta Parses It:**
  1. Safely inflates the zlib payload (`BinaryHelpers.inflateSafe`, bounded to 2 MiB max output to prevent zip bombs).
  2. Decodes the ImageMagick-style hex payload (`BinaryHelpers.decodeRawHexProfile`).
  3. Parses the embedded little-endian (`II`) or big-endian (`MM`) TIFF header + IFD0 / ExifIFD / InteropIFD / IFD1 directly (`BinaryHelpers.parseExifTiff`).
- **Fields Parsed & Removed:**
  - `Warning` (`JUMBFBox pointer references previous IFD0 directory`), `Software` / `Creator` (`Picasa`)
  - `ExifVersion` (`0220`), `ExifByteOrder`, `ExifImageWidth`, `ExifImageHeight`
  - `Orientation`, `XResolution`, `YResolution`, `ResolutionUnit`
  - `InteropIndex` (`R98 - DCF basic file (sRGB)`), `InteropVersion` (`0100`)
  - `ImageUniqueID` (`68965bd4ddae57e40000000000000000`)
  - `ThumbnailImage`, `ThumbnailLength`, `ThumbnailOffset`
  - `SignificantBits` (`sBIT`)

---

## 2. Standard Camera, Editing & Color Profile Metadata

### JPEG Segments
| Marker | Hex | Category | Default (`Deep Clean`) | `Match Original` |
|---|---|---|---|---|
| `APP0` (JFIF) | `0xFFE0` | Structural | Kept | Kept |
| `APP1` (EXIF) | `0xFFE1` | `EXIF` | Removed | Removed |
| `APP1` (XMP) | `0xFFE1` | `XMP` | Removed | Removed |
| `APP2` (`ICC_PROFILE`) | `0xFFE2` | `ICC_PROFILE` | Removed | Kept |
| `APP2` (non-ICC vendor) | `0xFFE2` | `OTHER_ANCILLARY` | Removed | Removed |
| `APP3–APP10`, `APP15` | `0xFFE3–EA`, `0xFFEF` | `OTHER_ANCILLARY` / `C2PA_JUMBF` | Removed | Removed |
| `APP11` (JUMBF/C2PA) | `0xFFEB` | `C2PA_JUMBF` | Removed | Removed |
| `APP12` (PictureInfo/Ducky) | `0xFFEC` | `OTHER_ANCILLARY` | Removed | Removed |
| `APP13` (Photoshop/IPTC) | `0xFFED` | `IPTC_PHOTOSHOP` | Removed | Removed |
| `APP14` (Adobe transform) | `0xFFEE` | Structural | Kept | Kept |
| `COM` (Comment) | `0xFFFE` | `COMMENT` | Removed | Removed |
| Bytes after `EOI` | after `0xFFD9` | `TRAILING_DATA` | Removed | Removed |

> **ICC Profile Fields Detected & Reported:** `ProfileCMMType`, `ProfileVersion`, `ProfileClass`, `ColorSpaceData`, `PrimaryPlatform`, `DeviceManufacturer`, `ProfileCreator`, `ProfileDescription` (e.g., `Display P3`, `sRGB`), `ProfileCopyright`.

### PNG Chunks
- **Always Preserved (Critical / Alpha / APNG):** `IHDR`, `PLTE`, `IDAT`, `IEND`, `tRNS`, `acTL`, `fcTL`, `fdAT`
- **Color Profile Chunks (`iCCP`, `sRGB`, `gAMA`, `cHRM`):** Removed by default in **Deep Clean**; unchecked (`WILL KEEP`) in **Match Original**
- **Always Flagged for Removal:** `caBX`, `jUMb`, `eXIf`, `tEXt`, `zTXt`, `iTXt`, `tIME`, `sBIT`, `pHYs`, and any other unknown ancillary chunk, plus hidden trailing bytes after `IEND`

### WebP (RIFF) Chunks
- **Flagged for Removal:** `EXIF`, `XMP `, `C2PA`/`c2pa`, `JUMB`/`jumb`, `ICCP` (default removed in **Deep Clean**, kept in **Match Original**), and trailing bytes after the declared RIFF length
- **`VP8X` Header Patching:** After inspecting which chunks are actually kept vs stripped, RemMeta rewrites the `VP8X` feature flag byte accurately:
  - Bit `0x20` (`ICCP`) — kept only if `ICCP` is kept
  - Bit `0x08` (`EXIF`) — kept only if `EXIF` is kept
  - Bit `0x04` (`XMP`) — kept only if `XMP ` is kept

### GIF Extensions
- **Preserved:** Header (`GIF87a`/`GIF89a`), color tables, image descriptors, graphic control extensions (`0xF9`), plain text extensions (`0x01`), and animation looping extensions (`NETSCAPE2.0`, `ANIMEXTS1.0`)
- **Flagged for Removal:** Comment extensions (`0xFE`), non-loop application extensions (such as `XMP DataXMP` or C2PA markers), and trailing bytes after trailer `0x3B`

---

## 3. Selective Keep/Remove (`blockKey`) System

Every detected block receives a deterministic `blockKey` derived from its container format, sequential index, and marker tag:
- JPEG: `JPEG:<idx>:<tag>` or `JPEG:trailing`
- PNG: `PNG:<idx>:<chunkType>` or `PNG:trailing`
- WebP: `WEBP:<idx>:<fourCC>` or `WEBP:trailing`
- GIF: `GIF:<idx>:<COM|APP>` or `GIF:trailing`

1. During the pre-clean scan (`MetadataEngine.inspect`), all blocks are discovered and populated with their `blockKey`.
2. By default (`keptBlockKeys = emptySet()` in **Deep Clean**), every block is checked (`removed = true`).
3. Unchecking any block inside **`VIEW META`** adds its `blockKey` to `item.keptBlockKeys`.
4. During stripping (`MetadataEngine.strip`), any block whose `blockKey` is in `keptBlockKeys` is copied straight into the output byte-for-byte.
5. During post-clean verification, `StripOutcome.isVerifiedClean` subtracts the expected `(marker, sizeBytes)` multiset of user-kept blocks from `remainingFindings`, verifying **zero unintended metadata** survives.
