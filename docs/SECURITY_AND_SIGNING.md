# Security, Privacy & Release Signing

## 1. Permission & Manifest Audit

Verified via `aapt2 dump permissions` and `aapt2 dump badging` on `RemMeta-v1.3.0.apk`:

| Permission / Flag | Status | Notes |
|---|---|---|
| `INTERNET` | **NOT requested** | 100% offline; cannot upload or leak images |
| `ACCESSIBILITY_SERVICE` | **NOT present** | Common malware trigger on banking apps — completely absent |
| `SYSTEM_ALERT_WINDOW` | **NOT requested** | Cannot draw overlays over other apps |
| `READ_SMS` / `RECEIVE_SMS` | **NOT requested** | Cannot read OTPs |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | **NOT present** | Cannot inspect notifications |
| `REQUEST_INSTALL_PACKAGES` | **NOT requested** | Cannot install other APKs |
| `QUERY_ALL_PACKAGES` | **NOT requested** | Cannot enumerate installed apps |
| `android:debuggable` | **`false`** | R8-minified release build |
| `android:allowBackup` | **`false`** | Disables cloud/ADB app backup extraction |
| `WRITE_EXTERNAL_STORAGE` | `maxSdkVersion="28"` | Used **only** on Android 8–9; ignored on Android 10–15 |
| `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Internal (AndroidX) | Standard non-exported broadcast guard |

---

## 2. Why Payment / UPI Apps (e.g., Paytm, PhonePe) Can Flag Sideloaded APKs

When earlier prototypes (`CleanMeta v1.0.0` / `v1.1.0`) triggered warnings in Paytm, the APK audit uncovered the exact cause:

1. **Debug Signing Certificate (`CN=Android Debug`) — Fixed in `v1.2.0` / `v1.3.0`**
   - Earlier builds used `signingConfigs.getByName("debug")` (`CN=Android Debug, O=Android, C=US`) with **v2-only** signing (`v3: false`).
   - Indian UPI/banking SDKs inspect `PackageManager.GET_SIGNING_CERTIFICATES` and explicitly flag non-system apps signed with the default Android Debug certificate as tampered or untrusted.
   - **RemMeta v1.3.0** disables debug fallback in `app/build.gradle.kts` and is signed with a dedicated **RSA-4096** release certificate (`CN=RemMeta, OU=Release, O=RemMeta App, C=IN`) with **APK Signature Scheme v2 + v3** enabled.

2. **Installer Source Check (`installerPackageName != com.android.vending`)**
   - Some strict UPI/banking apps warn about **any** APK sideloaded via Chrome, Files, or ADB regardless of its certificate. If a generic "app from unknown source" warning persists even with a release-signed APK, only distributing via Google Play Store (e.g., Internal Testing or Internal App Sharing) satisfies an installer-origin check.

3. **Device Developer Options / USB Debugging**
   - Having **Developer Options** or **USB Debugging** enabled while installing/testing APKs causes many Indian UPI apps to warn or block transactions independently of RemMeta. Turning USB Debugging off resolves that check.

---

## 3. Signing Your Own Release Build

Private signing keys (`*.jks`, `*.keystore`) and `keystore.properties` are strictly gitignored — **never commit them**.

### Generate a Release Keystore
```bash
keytool -genkeypair -v \
  -keystore remmeta-release.jks \
  -alias remmeta_release \
  -keyalg RSA -keysize 4096 -validity 10000 \
  -dname "CN=RemMeta, OU=Release, O=Your Name, C=IN"
```

### Option A: `keystore.properties` (project root, gitignored)
```properties
storeFile=/absolute/path/to/remmeta-release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=remmeta_release
keyPassword=YOUR_KEY_PASSWORD
```

### Option B: Environment Variables (recommended for CI)
```bash
export REMMETA_STORE_FILE=/absolute/path/to/remmeta-release.jks
export REMMETA_STORE_PASSWORD=YOUR_STORE_PASSWORD
export REMMETA_KEY_ALIAS=remmeta_release
export REMMETA_KEY_PASSWORD=YOUR_KEY_PASSWORD

gradle assembleRelease
```

### Verify Signature & Checksum
```bash
apksigner verify --verbose --print-certs app/build/outputs/apk/release/app-release.apk
sha256sum app/build/outputs/apk/release/app-release.apk
```

---

## 4. Official `RemMeta-v1.4.0.apk` Verification Details

- **SHA-256 (APK):** `d7c796d65dde6bc6ffb79bdfb049b8b7a6612dc2b963cba7dcd7096a68a5f58f`
- **Signer DN:** `CN=RemMeta, OU=Release, O=RemMeta App, C=IN`
- **Signer Certificate SHA-256:** `7dc67bee7c87d558a6c986f496f9ceab4cd6911eb48be0fb6f44644ed47e2d04`
- **Key Algorithm:** RSA 4096-bit
- **Signature Schemes:** v2 (`true`), v3 (`true`)
