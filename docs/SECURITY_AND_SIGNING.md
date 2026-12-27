# Security, Privacy & Release Signing

## 1. Permission & Manifest Audit

Verified via `aapt2 dump permissions` and `aapt2 dump xmltree` on `RemMeta-v1.4.1.apk`:

| Permission / Flag | Status | Notes |
|---|---|---|
| `INTERNET` | **NOT requested** | 100% offline; cannot upload or leak images |
| `ACCESSIBILITY_SERVICE` | **NOT present** | Common malware trigger on banking apps — completely absent |
| `SYSTEM_ALERT_WINDOW` | **NOT requested** | Cannot draw overlays over other apps |
| `READ_SMS` / `RECEIVE_SMS` | **NOT requested** | Cannot read OTPs |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | **NOT present** | Cannot inspect notifications |
| `REQUEST_INSTALL_PACKAGES` | **NOT requested** | Cannot install other APKs |
| `QUERY_ALL_PACKAGES` | **NOT requested** | Cannot enumerate installed apps |
| `android:debuggable` | **`false`** | R8-shrunk release build (`-dontobfuscate` for readable symbols) |
| `android:allowBackup` | **`false`** | Disables cloud/ADB app backup extraction |
| `android:largeHeap` | **`false` (removed)** | Removed unnecessary heap flag in `v1.4.1` |
| `WRITE_EXTERNAL_STORAGE` | `maxSdkVersion="28"` | Used **only** on Android 8–9; ignored on Android 10–15 |
| `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | Internal (AndroidX) | Standard non-exported broadcast guard |

---

## 2. Why Payment / UPI Apps (e.g., Paytm, PhonePe) Can Flag Sideloaded APKs

When earlier prototypes (`CleanMeta v1.0.0` / `v1.1.0`) triggered warnings in Paytm, the APK audit uncovered the exact cause:

1. **Debug Signing Certificate (`CN=Android Debug`) — Fixed in `v1.2.0`+**
   - Earlier builds used `signingConfigs.getByName("debug")` (`CN=Android Debug, O=Android, C=US`) with **v2-only** signing (`v3: false`).
   - Indian UPI/banking SDKs inspect `PackageManager.GET_SIGNING_CERTIFICATES` and explicitly flag non-system apps signed with the default Android Debug certificate as tampered or untrusted.
   - **RemMeta** disables debug fallback in `app/build.gradle.kts` and is signed with a dedicated **RSA-4096** release certificate (`CN=RemMeta, OU=Release, O=RemMeta App, C=IN`) with **APK Signature Scheme v2 + v3** enabled.

2. **Installer Source Check (`installerPackageName != com.android.vending`)**
   - Some strict UPI/banking apps warn about **any** APK sideloaded via Chrome, Files, or ADB regardless of its certificate. If a generic "app from unknown source" warning persists even with a release-signed APK, only distributing via Google Play Store (e.g., Internal Testing or Internal App Sharing) satisfies an installer-origin check.

3. **Device Developer Options / USB Debugging**
   - Having **Developer Options** or **USB Debugging** enabled while installing/testing APKs causes many Indian UPI apps to warn or block transactions independently of RemMeta. Turning USB Debugging off resolves that check.

---

## 3. Handling `Android:Evo-gen [Trj]` (Avast / AVG / OEM Phone Manager False Positive)

OEM phone scanners (such as Vivo iManager, Xiaomi/Redmi Security, Oppo/OnePlus/Realme, or Avast/AVG Mobile Security) use Avast's cloud/ML heuristic signature **`Android:Evo-gen [Trj]`**, which frequently false-positives on small, newly signed, sideloaded Android APKs.

**Why RemMeta cannot act as a remote Trojan/backdoor:**
- Zero `INTERNET` permission — cannot connect to any server or C2 host.
- Zero Accessibility, Overlay, SMS, Notification Listener, `QUERY_ALL_PACKAGES`, or `REQUEST_INSTALL_PACKAGES` permissions.
- Zero native `.so` libraries (`extractNativeLibs="false"`).

**Structural hardening applied in `v1.4.1`:**
1. Aligned `namespace`, Kotlin package paths (`com.remmeta.app.*`), styles (`Theme.RemMeta`), and manifest Activity (`com.remmeta.app.ui.MainActivity`) with `applicationId = "com.remmeta.app"` (removed the `com.cleanmeta.app` vs `com.remmeta.app` mismatch that heuristics flag as a repackaged app).
2. Added `-dontobfuscate` to `app/proguard-rules.pro` while keeping R8 code & resource shrinking active, so class/method names stay readable to antivirus scanners instead of scrambled `a.a.b` bytecode.
3. Removed the unnecessary `android:largeHeap="true"` manifest flag.

**Permanent vendor-side resolution (for self-hosted / sideloaded builds):**
1. Scan your APK at https://www.virustotal.com to confirm clean detection across other engines.
2. Submit the APK + VirusTotal link as a false positive to Avast: https://www.avast.com/false-positive-file-form.php#android
3. **Reuse one permanent release keystore** across all future versions instead of regenerating a new key per build — antivirus and Play Protect reputation is tied to the signing certificate, so rotating certificates resets trust to zero.
4. For zero sideloading warnings across OEM scanners and UPI apps, publish via **Google Play Internal Testing / App Sharing** (`com.android.vending`).

---

## 4. Signing Your Own Release Build

Private signing keys (`*.jks`, `*.keystore`) and `keystore.properties` are strictly gitignored — **never commit them**.

### Generate a Permanent Release Keystore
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

## 5. Official `RemMeta-v1.4.1.apk` Verification Details

- **SHA-256 (APK):** `ec639618fd52f4cafa3e2914c2dd973fb1a553c3614739c28a8b4e8b54f01603`
- **Size:** `1,895,765` bytes (`1.81 MiB`)
- **Signer DN:** `CN=RemMeta, OU=Release, O=RemMeta App, C=IN`
- **Signer Certificate SHA-256:** `e0560f2e4349c47b20cb44c5fb5da9882748410a3fd0530a8d70ba6ab9c8c632`
- **Key Algorithm:** RSA 4096-bit
- **Signature Schemes:** v2 (`true`), v3 (`true`)
