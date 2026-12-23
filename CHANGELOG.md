# Changelog

All notable changes to **RemMeta** are documented here.

## [1.3.0] — 2026-12-22
### Added
- **Per-block selective keep/remove checkboxes** inside the `VIEW META` pane:
  - All detected metadata blocks start **checked (`WILL REMOVE`)** by default.
  - Unchecking any block immediately moves it from **`Will Remove`** to **`Will Keep`**, updates the **Found / Will Remove / Will Keep** stat tiles, tab counts, and card summary chip live.
  - Binary strippers (`JPEG`, `PNG`, `WebP`, `GIF`) now assign deterministic `blockKey` IDs and honor exact `keptBlockKeys` — preserving unchecked blocks byte-for-byte (including WebP `VP8X` flag bits and suppressing EXIF rotation baking when EXIF is kept).
- Unit test `selectiveKeep_preservesOnlyUncheckedBlocksAndUpdatesVp8xFlags` (7/7 passing).

### Changed
- Rebranded app from **CleanMeta** to **RemMeta** (`com.remmeta.app`, output directory `Pictures/RemMeta/`).
- Brand-new adaptive app icon & matching header logo (rounded photo frame with removed corner metadata tag & cyan sparkle).
- Default mode changed to **Deep Clean** so every detected block starts checked for removal.
- Signed with dedicated RSA-4096 release certificate (`CN=RemMeta, OU=Release, O=RemMeta App, C=IN`), APK Signature Scheme **v2 + v3**.

## [1.2.0] — 2026-12-22
### Added
- **`Modify original` mode** (opt-in toggle, default OFF) to overwrite selected images directly in their same selected folder using safe `"wt"` / `"rwt"` truncation, confirmation dialog, and Android 11+ `MediaStore.createWriteRequest()` consent.
- Custom `OpenMultipleWritableDocuments` contract requesting read + write + persistable URI permissions.
- Dedicated RSA-4096 release signing configuration (`keystore.properties` / env vars) with **v2 + v3** signing to eliminate `CN=Android Debug` warnings in UPI/banking apps like Paytm.

## [1.1.0] — 2026-12-22
### Added
- Automatic 5× parallel pre-clean metadata scan on image selection.
- Dedicated **`VIEW META`** button and live metadata summary chip under every image card.
- Upgraded Metadata Inspector bottom sheet with thumbnail, **Found / Will Remove / Will Keep** stat tiles, filter tabs (`All` / `Will Remove` / `Will Keep`), two-column key/value tables, and single-image **Clean This Image** / **Share Clean** button.
- Instant mode reclassification helper (`MetadataEngine.reclassifyForMode`) without re-reading disk bytes.

## [1.0.0] — 2026-12-21
### Added
- Initial release (`CleanMeta`, 1.71 MiB APK).
- Pure-Kotlin lossless binary metadata strippers for JPEG (`APP11` C2PA/JUMBF, `APP1` EXIF/XMP, `APP13`, `COM`, optional `APP2`), PNG (`caBX`, `zTXt Raw profile type APP1`, `tEXt`, `iTXt`, `eXIf`, `sBIT`, `pHYs`, `tIME`, optional ICC), WebP (`EXIF`, `XMP `, `C2PA`, `JUMB`, optional `ICCP`, `VP8X` updates), GIF (comments, XMP/C2PA extensions, keeps `NETSCAPE2.0`), and trailing bytes after `EOI`/`IEND`.
- Bounded 5-worker parallel coroutine runner (`Semaphore(5)`) with live `W1`–`W5` status pills.
- Material 3 light & dark UI, Scoped Storage saving, auto-bake rotation, and 6 JVM unit tests.
