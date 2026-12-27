# RemMeta

**Inspect, select, copy, and losslessly remove AI provenance & hidden metadata across images on Android — 100% offline, 5× parallel, and only 1.81 MiB.**

[![Release](https://img.shields.io/badge/release-v1.4.1-10B981)](https://github.com/avin045/RemMeta/releases/latest)
[![APK Size](https://img.shields.io/badge/APK%20size-1.81%20MiB-0EA5E9)](https://github.com/avin045/RemMeta/releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%E2%80%9335)-3DDC84)](https://github.com/avin045/RemMeta/releases/latest)
[![Offline](https://img.shields.io/badge/network-0%20permissions%20(offline)-111A2E)](docs/SECURITY_AND_SIGNING.md)
[![License: MIT](https://img.shields.io/badge/License-MIT-slate.svg)](LICENSE)

---

## Download Latest APK

Grab the signed release APK from the **[Releases page](https://github.com/avin045/RemMeta/releases/latest)** (or directly from [`apk/RemMeta-v1.4.1.apk`](apk/RemMeta-v1.4.1.apk)):

| Field | Value |
|---|---|
| **Version** | `v1.4.1` (`versionCode = 6`) |
| **Package ID** | `com.remmeta.app` |
| **File** | `RemMeta-v1.4.1.apk` |
| **Size** | **1.81 MiB** (`1,895,765` bytes) |
| **SHA-256** | `ec639618fd52f4cafa3e2914c2dd973fb1a553c3614739c28a8b4e8b54f01603` |
| **Signing** | RSA-4096 release certificate (`CN=RemMeta, OU=Release, O=RemMeta App, C=IN`), APK Signature Scheme **v2 + v3** |
| **Compatibility** | Android 8.0 Oreo (API 26) → Android 15 (API 35) |
| **Output folder** | `Pictures/RemMeta/` (`_clean.<ext>` / `_meta.<ext>`), or **same selected folder** when **Modify original** is enabled |

> **Upgrading from an older build?** If Android rejects an in-place update due to a rotated release certificate, uninstall the previous `RemMeta`/`CleanMeta` version first before installing `v1.4.1`.

---

## Why RemMeta?

Modern AI generators (ChatGPT/OpenAI, Claude/Anthropic, Gemini, Adobe Firefly, etc.) and camera/gallery apps embed hidden **C2PA/JUMBF manifests**, **compressed APP1 hex profiles**, **EXIF/GPS tags**, **XMP/IPTC packets**, **embedded thumbnails**, and even **trailing bytes after `EOI`/`IEND`**.

Unlike heavy apps that decode and re-compress your photos (losing quality and bloating file sizes), **RemMeta**:
- Strips metadata **directly at the binary container level** (100% lossless pixel data for JPEG, PNG, WebP, and GIF)
- Shows you **every single detected metadata block and field** before you clean — and lets you **keep anything you want** with one tap
- Processes **5 images concurrently** with live `W1`–`W5` worker slot tracking
- Requests **no `INTERNET` permission** — your images never leave your phone

---

## Key Features

### 1. Unlimited Batch Selection & Share Sheet Support
- Uses Android's `OpenMultipleDocuments` contract (with writable & persistable URI flags) so you can select **as many images as you want** without hitting Photo Picker count limits.
- Registers as a system **Share Sheet target** (`ACTION_SEND` and `ACTION_SEND_MULTIPLE` for `image/*`) so you can share photos straight from Gallery or Files into RemMeta.

### 2. Automatic Pre-Clean Scan (5× Parallel)
- As soon as you select images, RemMeta scans them concurrently (5 at a time) on `Dispatchers.IO`.
- Every queue card immediately displays:
  - Image thumbnail, filename, detected **magic-byte format badge** (`JPG`, `PNG`, `WEBP`, `GIF`)
  - Status pill (`Scanning`, `AI Meta`, `Ready`, `Clean`, `W1`–`W5`, `Clean ✓`, `Replaced ✓`)
  - Removable size estimate and compact chip (`C2PA / AI • 11 to remove • 0 kept`)

### 3. `VIEW META` Button & Interactive Selective Keep/Remove Pane
- Every image card has a dedicated **`VIEW META`** button directly underneath it.
- Opening **`VIEW META`** displays:
  - Miniature thumbnail, format, original/clean size delta, and mode badge
  - Three live summary tiles: **`FOUND`**, **`WILL REMOVE`** / **`REMOVED`**, **`WILL KEEP`** / **`KEPT`**
  - Three dynamic filter tabs: **`All (N)`**, **`Will Remove (X)`**, **`Will Keep (Y)`**
  - Clean two-column key/value metadata cards for every detected chunk/marker
  - **Per-block checkboxes — all checked by default:**
    - Uncheck any block you want to keep → it **immediately moves from `Will Remove` into `Will Keep`** and updates all counts live.
    - Re-check it in `Will Keep` → it moves straight back into `Will Remove`.
    - During stripping, RemMeta honors your exact selections byte-for-byte (including preserving matching WebP `VP8X` flag bits and skipping EXIF rotation baking if you chose to keep EXIF).
    - If every block is unchecked, the action button disables cleanly as **`Nothing to Remove`**.
  - Single-image footer action: **`Clean This Image`** / **`Overwrite Original`** before cleaning, or **`Share Clean`** afterward.

### 4. Bounded 5-Worker Parallel Processing
- Powered by Kotlin Coroutines with a strict `Semaphore(permits = 5)` on `Dispatchers.IO`.
- Live **`W1`–`W5`** worker slot pills illuminate in real time as each image passes through `Scanning…` → `Stripping…` → `Overwriting…`/`Saving…` → `Verified Clean`.
- Supports graceful **Cancel** mid-batch without corrupting any file.

### 5. `Modify original` (In-Place Overwrite)
- Opt-in switch (default **OFF** for safety) that overwrites each selected image **directly inside its same selected folder** instead of saving a `_clean` copy to `Pictures/RemMeta/`.
- Displays an amber warning banner and a confirmation dialog before overwriting.
- Uses strict **write-after-compute truncation** (`"wt"`, falling back to `"rwt"` + `FileChannel.truncate(0)`) so zero leftover trailing metadata bytes can survive at the end of shorter files.
- Supports Android 11+ `MediaStore.createWriteRequest()` consent for shared Gallery URIs.
- Safely falls back to saving a `_clean` copy in `Pictures/RemMeta/` (and clearly labels why) if a URI is read-only or requires a format conversion (e.g., HEIC → JPG).

### 6. Auto-Bake Rotation & Format Fallback
- **Auto-bake rotation** (default **ON**): if a JPEG has a non-normal EXIF `Orientation` (`2..8`) **and** you are removing its EXIF block, RemMeta rotates the pixels cleanly before stripping so the image stays upright with zero `Orientation` tag. Normal photos (`0`/`1`/absent) remain **100% lossless binary strips**.
- **Unsupported container fallback**: HEIC, HEIF, AVIF, BMP, or other readable formats are decoded and re-encoded cleanly to strip all container metadata.

### 7. Post-Clean Verification Pass
- After stripping, RemMeta independently re-scans the cleaned output bytes and compares against any blocks you intentionally kept — confirming **0 unintended tracking or AI provenance blocks survive**.

### 8. Material 3 Light & Dark UI
- Crisp light and dark (obsidian) themes that follow your system setting automatically.
- Custom **RemMeta** adaptive vector icon (rounded photo frame with peeled/removed metadata corner tag & sparkle).

### 9. `Copy Meta` Tab — Selective Cross-Format Metadata Transfer
- Switch to the **`Copy Meta`** tab at the top of the app to copy metadata from **1 source image** into **1 or many target images** (processed **5× in parallel**).
- **Per-block checkboxes** (all checked by default, plus **`All`** / **`None`** quick actions) let you choose *exactly* which metadata blocks (`EXIF`, `XMP`, `C2PA / JUMBF`, `ICC_Profile`, `COM`, `zTXt`, `tEXt`, trailing bytes, etc.) to copy.
- **Full cross-format support:**
  - Same-format copies (`JPEG→JPEG`, `PNG→PNG`, `WebP→WebP`, `GIF→GIF`) preserve original segments/chunks **byte-for-byte**.
  - Cross-format copies normalize payloads cleanly (e.g., PNG `caBX` ↔ JPEG `APP11`, PNG `eXIf`/`zTXt APP1` ↔ JPEG `APP1` ↔ WebP `EXIF`, `iCCP` ↔ multi-segment `APP2` ↔ WebP `ICCP`, and auto-synthesizing WebP `VP8X` headers with accurate flag bits).
  - Unsupported target formats (e.g., `HEIC`/`AVIF`/`BMP`) are converted cleanly before injecting; format-unsupported blocks (e.g., `EXIF` into `GIF`) are transparently listed as **Skipped**.
- Includes **`Clear target metadata first`** (default ON; turn OFF to merge with existing target metadata) and **`Modify original`** (in-place overwrite with confirmation dialog & `MediaStore.createWriteRequest()` consent).
- Tap **`VIEW META`** on any finished target to inspect the exact resulting metadata inside the new image!

---

## Cleaning Modes

| Mode | Default Selection Behavior | Best For |
|---|---|---|
| **Deep Clean** *(default)* | Checks **ALL** detected metadata blocks (`WILL REMOVE`, `0` kept) including ICC color profiles (`APP2` / `iCCP` / `ICCP`), `sRGB`, `gAMA`, `cHRM`. | Maximum privacy — strip everything unless you manually uncheck a block. |
| **Match Original** | Checks all AI/C2PA, EXIF, XMP, IPTC, text/raw-APP1, comment, resolution, and trailing blocks, while **unchecking ICC color profiles** (`WILL KEEP`) to match camera/gallery color fidelity. | Preserving wide-gamut Display P3 colors while still stripping all AI & tracking metadata. |

> You can override **any** individual block in either mode inside the **`VIEW META`** pane.

---

## Supported Formats & Metadata Coverage

| Format | Strategy | Removed Blocks / Tags (All Toggleable) | Preserved Structural Data |
|---|---|---|---|
| **JPEG** (`.jpg`, `.jpeg`) | Lossless binary | `APP11` (JUMBF/C2PA — Claude/Anthropic, Firefly), `APP1` (EXIF, XMP, GPS, MakerNote, Thumbnail, Software, ImageUniqueID, Interop), `APP13` (Photoshop/IPTC), `APP12` (PictureInfo/Ducky), `APP3–APP10`, `APP15`, `COM` comments, optional `APP2` (`ICC_Profile`), trailing bytes after `EOI` (`FF D9`) | `SOI`, `APP0` (JFIF), `APP14` (Adobe color transform), `DQT`/`DHT`/`SOF`/`SOS` scan data (with proper `FF 00` byte-stuffing), `EOI` |
| **PNG** (`.png`) | Lossless binary | `caBX` / `jUMb` (C2PA/JUMBF — ChatGPT/OpenAI), `zTXt` (including `Raw profile type APP1` — Gemini/Picasa), `tEXt`, `iTXt`, `eXIf`, `tIME`, `sBIT`, `pHYs`, unknown private ancillary chunks, optional `iCCP`/`sRGB`/`gAMA`/`cHRM`, trailing bytes after `IEND` | PNG signature, `IHDR`, `PLTE`, `IDAT`, `tRNS`, APNG (`acTL`/`fcTL`/`fdAT`), `IEND` |
| **WebP** (`.webp`) | Lossless binary | `EXIF`, `XMP `, `C2PA`/`c2pa`, `JUMB`/`jumb`, optional `ICCP`, trailing bytes after RIFF payload (updates `VP8X` flag bits & RIFF size accurately) | `RIFF`/`WEBP` header, `VP8`/`VP8L`/`ANIM`/`ANMF`/`ALPH`, `VP8X` (with only kept flags set) |
| **GIF** (`.gif`) | Lossless binary | Comment extensions (`0xFE`), non-loop application extensions (`XMP DataXMP`, C2PA, etc.), trailing bytes after `0x3B` | `GIF87a`/`GIF89a` header, color tables, image frames, `NETSCAPE2.0` / `ANIMEXTS1.0` animation loops |
| **HEIC / HEIF / AVIF / BMP / other** | Clean re-encode | All container metadata stripped via `BitmapFactory` decode → clean re-encode → binary verify | Pixels |

See **[docs/METADATA_REFERENCE.md](docs/METADATA_REFERENCE.md)** for the full tag-by-tag inventory (ChatGPT, Claude, Gemini/Picasa, and ICC profiles).

---

## Documentation

| Document | Contents |
|---|---|
| **[docs/METADATA_REFERENCE.md](docs/METADATA_REFERENCE.md)** | Complete tag-by-tag specification covering ChatGPT (`caBX`), Claude (`APP11`), Gemini (`zTXt Raw APP1`), `original.jpg` ICC baseline, WebP `VP8X`, and GIF rules |
| **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** | System design, Mermaid diagrams for the 5-worker parallel pipeline & selective stripping, Scoped Storage / SAF overwrite mechanics, and APK size budget |
| **[docs/SECURITY_AND_SIGNING.md](docs/SECURITY_AND_SIGNING.md)** | Zero-network permission audit, UPI/Paytm security warning root-cause analysis, and release keystore signing guide |
| **[CHANGELOG.md](CHANGELOG.md)** | Version history (`v1.0.0` → `v1.4.1`) |
| **[CONTRIBUTING.md](CONTRIBUTING.md)** | Local setup, unit testing, adding new parsers, and PR checklist |

---

## Project Structure

```text
RemMeta/
├── apk/
│   └── RemMeta-v1.4.1.apk                # Prebuilt release-signed APK (1.81 MiB, v2+v3)
├── app/
│   ├── build.gradle.kts                  # com.remmeta.app, AGP 8.5.2, Kotlin 1.9.24, R8 + v2/v3 signing
│   ├── proguard-rules.pro                # R8 shrinking with -dontobfuscate for readable AV symbols
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml       # Minimal permissions, SEND/SEND_MULTIPLE, FileProvider
│       │   ├── java/com/remmeta/app/
│       │   │   ├── metadata/             # Pure-Kotlin binary parsers, strippers & cross-format copier
│       │   │   │   ├── BinaryHelpers.kt
│       │   │   │   ├── GifMetadataStripper.kt
│       │   │   │   ├── JpegMetadataStripper.kt
│       │   │   │   ├── MetadataCopier.kt
│       │   │   │   ├── MetadataEngine.kt
│       │   │   │   ├── MetadataModels.kt
│       │   │   │   ├── PngMetadataStripper.kt
│       │   │   │   └── WebpMetadataStripper.kt
│       │   │   ├── processing/
│       │   │   │   └── ImageProcessor.kt # 5× parallel Semaphore runner (remove & copy), overwrite & save
│       │   │   ├── ui/
│       │   │   │   ├── CopyTargetAdapter.kt
│       │   │   │   ├── ImageQueueAdapter.kt
│       │   │   │   └── MainActivity.kt   # Remove/Copy tabs, writable SAF picker & checkbox inspector
│       │   │   └── util/
│       │   │       └── FormatUtils.kt
│       │   └── res/                      # Material 3 light/dark themes, RemMeta icon & XML layouts
│       └── test/java/com/remmeta/app/metadata/
│           ├── MetadataCopierTest.kt     # 6 JVM tests for same/cross-format selective metadata copying
│           └── MetadataEngineTest.kt     # 7 JVM tests covering formats & selective keep
├── docs/
│   ├── ARCHITECTURE.md
│   ├── METADATA_REFERENCE.md
│   └── SECURITY_AND_SIGNING.md
├── CHANGELOG.md
├── CONTRIBUTING.md
├── LICENSE
├── build.gradle.kts
├── gradle.properties
├── settings.gradle.kts
└── README.md
```

---

## Build & Test From Source

### Prerequisites
- **JDK 17+** (tested with OpenJDK 21)
- **Gradle 8.8+**
- **Android SDK 35** (Build-Tools 35.0.0)

### 1. Run Unit Tests
```bash
gradle testDebugUnitTest
```

Runs all 7 pure-JVM tests in `MetadataEngineTest`:
- `chatGptPng_removesCaBxC2paAndTrailingBytes`
- `geminiPng_removesSbitAndZtxtRawApp1Picasa`
- `claudeJpeg_removesApp11C2paAndKeepsJfifAndScanData`
- `originalJpeg_iccKeptInMatchOriginalAndRemovedInDeepClean`
- `webp_stripsExifXmpC2paAndClearsVp8xFlags`
- `gif_removesCommentAndXmpWhilePreservingNetscapeLoop`
- `selectiveKeep_preservesOnlyUncheckedBlocksAndUpdatesVp8xFlags`

### 2. Build Signed Release APK
Supply your own release keystore via `keystore.properties` (gitignored) or environment variables — see **[docs/SECURITY_AND_SIGNING.md](docs/SECURITY_AND_SIGNING.md)**:

```bash
export REMMETA_STORE_FILE=/path/to/remmeta-release.jks
export REMMETA_STORE_PASSWORD=your_store_password
export REMMETA_KEY_ALIAS=remmeta_release
export REMMETA_KEY_PASSWORD=your_key_password

gradle assembleRelease
```

Output APK: `app/build/outputs/apk/release/app-release.apk` (~1.81 MiB).

---

## Privacy

RemMeta operates **100% locally on your device**:
- Zero `INTERNET` permission
- Zero analytics, crash trackers, or third-party SDKs beyond standard AndroidX/Material/Coroutines
- Zero image uploads

---

## License

Licensed under the [MIT License](LICENSE) — © 2026 avin045.
