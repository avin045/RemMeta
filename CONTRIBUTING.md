# Contributing to RemMeta

Thank you for helping keep images private and metadata-free!

## Development Setup
1. Install **JDK 17+** (or 21), **Gradle 8.8+**, and **Android SDK 35** (Build-Tools 35.0.0).
2. Create `local.properties` (gitignored) pointing to your SDK:
   ```properties
   sdk.dir=/path/to/android-sdk
   ```
3. Run tests to verify your environment:
   ```bash
   gradle testDebugUnitTest
   ```

## Guidelines
- **Keep the metadata engine pure Kotlin:** Everything inside `app/src/main/java/com/cleanmeta/app/metadata/` must remain free of Android framework imports so it stays 100% unit-testable on the JVM.
- **Preserve deterministic `blockKey` IDs:** Whenever adding a new parser or chunk rule, emit a unique deterministic `blockKey`, check `keptBlockKeys`, and verify post-clean output with `MetadataEngineTest`.
- **Keep APK size minimal:** Avoid heavy third-party image/metadata libraries; prefer focused pure-Kotlin binary parsers and vector drawables.
- **Never add network or invasive permissions:** RemMeta is strictly offline (`0` `INTERNET` permission) and must stay clean for banking/UPI app security scanners.
- **Never commit secrets:** Keep `*.jks`, `*.keystore`, and `keystore.properties` out of git.

## Adding Support for a New Format or Metadata Block
1. Create or extend a stripper under `metadata/`.
2. Detect format by **magic bytes** inside `MetadataEngine.detectFormat`.
3. Honor `keptBlockKeys` so users can uncheck any newly detected block in `VIEW META`.
4. Add unit tests with synthetic binary fixtures in `MetadataEngineTest.kt`.
5. Run `gradle testDebugUnitTest assembleDebug` before opening a pull request.
