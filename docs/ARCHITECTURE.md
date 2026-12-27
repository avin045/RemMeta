# Architecture Overview

RemMeta is built as a lightweight, zero-bloat native Android app using **Kotlin + Material 3 Views (ViewBinding)** with a **pure-Kotlin binary metadata engine** that has zero Android framework dependencies.

---

## 1. High-Level Pipeline

```mermaid
flowchart TD
    A["User Picks Images (OpenMultipleWritableDocuments) or Shares via Intent"] --> B["Queue Added (ImageQueueItem[])"]
    B --> C["Auto Pre-Clean Scan (Semaphore = 5, Dispatchers.IO)"]
    C --> D["Queue Cards Show Format, AI Badge, Removable Bytes & VIEW META Button"]
    D --> E["Optional: User Opens VIEW META Pane & Unchecks Blocks to Keep"]
    E --> F["User Taps Clean N Images / Overwrite N Originals"]
    F --> G{"Modify original enabled?"}
    G -- Yes & MediaStore URI (API 30+) --> H["MediaStore.createWriteRequest() Consent Dialog"]
    G -- No / SAF URI --> I["Parallel Batch Runner (Semaphore = 5, W1–W5 Slots)"]
    H --> I
    I --> J["Read Bytes -> MetadataEngine.strip(bytes, DEEP_CLEAN, keptBlockKeys)"]
    J --> K{"Format Supported?"}
    K -- JPEG/PNG/WebP/GIF --> L["Lossless Binary Strip (+ Optional Pixel Rotation if EXIF Not Kept)"]
    K -- HEIC/AVIF/BMP/Other --> M["BitmapFactory Decode -> Clean Re-encode -> Binary Strip"]
    L --> N["Post-Clean Verification Pass (Re-scan Output Bytes)"]
    M --> N
    N --> O{"Save Target"}
    O -- Modify original & same format --> P["Safe Truncated Overwrite ('wt' / 'rwt' + truncate(0))"]
    O -- Default / Read-only / Format changed --> Q["Save Copy to Pictures/RemMeta/ (*_clean.ext)"]
```

---

## 2. Layer Responsibilities

| Package | Responsibility | Framework Dependency |
|---|---|---|
| `com.remmeta.app.metadata` | Magic-byte detection, binary container parsers (JPEG, PNG, WebP, GIF), TIFF IFD reader, C2PA/JUMBF field extractor, zlib hex-profile decoder, selective `blockKey` stripping, and verification | **None** (100% pure Kotlin / JVM-testable) |
| `com.remmeta.app.processing` | `ImageProcessor` managing bounded 5-worker concurrency (`Semaphore(5)`), live worker slot assignment (`W1`–`W5`), orientation baking, fallback bitmap re-encoding, safe in-place overwrite, and Scoped Storage saving | Android `ContentResolver`, `BitmapFactory`, `MediaStore`, `FileProvider` |
| `com.remmeta.app.ui` | `MainActivity` (writable SAF picker, share receiver, mode & overwrite toggles, confirmation dialog, interactive checkbox inspector sheet) & `ImageQueueAdapter` (LRU-cached thumbnails, diffed updates) | AndroidX, Material 3, ViewBinding |
| `com.remmeta.app.util` | `FormatUtils` (byte formatting, filename sanitization, `OpenableColumns` metadata lookup, downsampled `RGB_565` thumbnail loading) | Android `BitmapFactory`, `ContentResolver` |

---

## 3. Bounded 5-Worker Parallelism

RemMeta guarantees **at most 5 images execute concurrently**, regardless of whether the user selects 5, 50, or 500 images:

- Uses a Kotlin coroutine `Semaphore(permits = 5)` on `Dispatchers.IO`.
- A `Mutex`-guarded `activeSlots` set assigns each active coroutine a visible slot number (`1`..`5`).
- `MainActivity` reflects slot activity in real time via the `W1`–`W5` indicator bar and per-card worker pills.
- Cancelling the batch cancels pending coroutines cleanly without leaving partially written files (in-memory stripping completes before opening any output stream).

---

## 4. Safe In-Place Overwrite (`Modify original`)

Overwriting files on modern Android requires handling two storage models cleanly:

1. **SAF Document Picker (`OpenMultipleWritableDocuments`):**
   - Subclasses `ActivityResultContracts.OpenMultipleDocuments()` and adds:
     - `Intent.FLAG_GRANT_READ_URI_PERMISSION`
     - `Intent.FLAG_GRANT_WRITE_URI_PERMISSION`
     - `Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION`
   - Calls `takePersistableUriPermission` with read+write flags (gracefully falling back to read-only if a provider refuses persistable write).
2. **Shared Gallery (`MediaStore`) URIs on Android 11+ (API 30+):**
   - Detects `content://media/...` URIs and requests one batch consent prompt via `MediaStore.createWriteRequest()`.
3. **Zero-Corruption Truncation Protocol:**
   - Cleaned bytes are computed and verified **completely in memory** first.
   - Only if non-empty and format matches original format does RemMeta open `openOutputStream(uri, "wt")` (write + truncate).
   - If `"wt"` is unsupported, it falls back to `openFileDescriptor(uri, "rwt")` + explicit `out.channel.truncate(0L)` before writing.
   - If a provider is read-only (e.g., remote cloud item) or a format conversion occurred (e.g., HEIC → JPG), RemMeta **never** corrupts the original — it saves a `_clean` copy in `Pictures/RemMeta/` and explicitly labels the result.

---

## 5. Orientation Baking Guard

Many phone cameras save JPEGs rotated sideways with an EXIF `Orientation` tag (`2..8`).
- If **Auto-bake rotation** is ON **and** the user has **NOT** unchecked EXIF to keep it, RemMeta decodes, applies the `Matrix` rotation, re-encodes, and re-runs the binary stripper so the image looks upright with **no** `Orientation` tag.
- If `Orientation` is `0`/`1`/absent — or if the user unchecked EXIF to preserve it — RemMeta performs **100% lossless binary stripping** with zero pixel re-encoding.

---

## 6. Why the APK Is Only 1.81 MiB

- Native **Kotlin + Material 3 XML Views** (no Flutter/React Native/Compose runtime overhead)
- Custom **pure-Kotlin binary parsers** (~1,000 lines, replacing multi-megabyte metadata libraries)
- **R8 code & resource shrinking** (`isMinifyEnabled = true`, `isShrinkResources = true`, with `-dontobfuscate` to keep readable symbol names)
- Vector-only icons and adaptive launcher art (no raster drawable bloat across `mdpi`–`xxxhdpi`)
