# TallyZero for Android

An original, clean-room, self-hostable zero-based budgeting Android client built with **Kotlin**, **Jetpack Compose**, **Material 3**, **Room**, and **MVVM**. Connects exclusively to your TallyZero Phase 1 `/api/v1` server.

---

## 1. Installing the Sideload APK

1. Download `TallyZero-v1.0.0.apk` to your Android device (Android 8.0 / API 26 or newer).
2. Enable **Install unknown apps** for your browser or file manager if prompted.
3. Open the APK and tap **Install**.
4. On the Sign-In screen, confirm or edit your **Server Address** (defaults to `https://budget.example.com`), tap **Test**, and sign in with your TallyZero account (including TOTP 2FA if enabled).

### Verifying the APK Signature (Optional)

Every official release APK is signed with the same persistent 4096-bit RSA release key so future updates upgrade cleanly in place without wiping your offline cache. Verify an APK on Linux/macOS with:

```bash
apksigner verify --verbose --print-certs TallyZero-v1.0.0.apk
sha256sum TallyZero-v1.0.0.apk
```

Compare the printed signing certificate SHA-256 fingerprint against your previous release to confirm continuity before installing an upgrade.

---

## 2. Building from Source

### Prerequisites
- **OpenJDK 17**
- **Android SDK** with Platform **35** (`android-35`) and Build Tools **35.0.0**

### Configure SDK & Signing
1. Point Gradle at your Android SDK in `local.properties` (or set `ANDROID_HOME`):
   ```properties
   sdk.dir=/path/to/android-sdk
   ```
2. *(Optional, for signed release APKs)* Copy `signing.properties.example` to `signing.properties` and fill in your keystore path, alias, and passwords. If you prefer to keep the signing file outside the repository, set the `TALLYZERO_SIGNING_PROPERTIES` environment variable to its absolute path (for example `export TALLYZERO_SIGNING_PROPERTIES=/secure/path/signing.properties`); when that file exists it is used instead of `android/signing.properties`. Never commit `signing.properties` or `.jks`/`.keystore` files.

### Build & Test Commands

```bash
# Run all unit tests (JUnit 4 + Robolectric + MockWebServer + Room in-memory)
./gradlew testDebugUnitTest

# Build a debug APK
./gradlew assembleDebug

# Build a minified, resource-shrunk release APK
./gradlew assembleRelease
# Output: app/build/outputs/apk/release/app-release.apk
```

### Running on an Android Emulator
When running the Phase 1 backend locally on your development machine (e.g. `http://localhost:8080`), enter:

```text
http://10.0.2.2:8080
```

in the app's **Server Address** field. `network_security_config.xml` permits cleartext HTTP strictly for local loopback and emulator host addresses (`localhost`, `127.0.0.1`, `10.0.2.2`) while enforcing HTTPS for all remote servers.

### Personal F-Droid Repository Setup
This directory includes standard Fastlane metadata under `fastlane/metadata/android/en-US/` and an F-Droid build recipe template at `fdroid/com.tallyzero.app.yml`.
- To publish to a personal F-Droid repo with `fdroidserver`, place the signed APK in your repo's `repo/` folder (or point `fdroid/com.tallyzero.app.yml` at your Git remote and tag) and run `fdroid update --create-metadata`.

---

## 3. Architecture & Offline Sync Model

- **Strict Integer Cents:** Every monetary value in Room, calculations, and UI formatting uses `Long` integer cents—never `Float` or `Double`.
- **Encrypted Token Storage:** Access and refresh JWTs are encrypted with `AES/GCM/NoPadding` using a 256-bit key stored in `AndroidKeyStore` and persisted in Jetpack DataStore Preferences. `android:allowBackup="false"` prevents unencrypted cloud backups.
- **Dynamic Server Routing:** `DynamicBaseUrlInterceptor` rewrites OkHttp request URLs at runtime from `ServerConfigStore`, and `TokenRefreshAuthenticator` performs synchronized single-flight JWT refresh on `401`.
- **Offline Cache & Incremental Sync:**
  - Room caches budgets, category groups, line items, transactions, splits, recurring bills, and a FIFO `pending_mutations` outbox.
  - `SyncEngine` replays queued offline mutations, pulls incremental changes via `GET /api/v1/sync/changes?since_seq=<seq>`, and schedules 15-minute periodic sync via WorkManager.
  - **Conflict Resolution:** If another device modified the same record while offline (`409`/`412`), the mutation is flagged as a conflict and surfaced in the Budget and Settings tabs with explicit **Keep Server** and **Retry Mine** actions.
  - **Per-User Isolation:** Signing out or switching accounts wipes all local Room tables, cancels background sync workers, and clears encrypted tokens.

---

## 4. Permissive Dependencies & Licenses

Zero GPL/AGPL dependencies are used.

| Library | Version | License | Scope |
|---|---|---|---|
| Kotlin & Kotlin Coroutines | 2.1.0 / 1.9.0 | Apache-2.0 | Runtime |
| kotlinx.serialization | 1.7.3 | Apache-2.0 | Runtime |
| AndroidX Core, Activity, Lifecycle, Navigation | BOM / 1.15.0 / 2.8.7 | Apache-2.0 | Runtime |
| Jetpack Compose & Material 3 | BOM 2024.12.01 | Apache-2.0 | Runtime |
| AndroidX DataStore Preferences | 1.1.1 | Apache-2.0 | Runtime |
| AndroidX Room (runtime, ktx, compiler via KSP) | 2.6.1 | Apache-2.0 | Runtime |
| AndroidX WorkManager | 2.10.0 | Apache-2.0 | Runtime |
| OkHttp 4 & Logging Interceptor | 4.12.0 | Apache-2.0 | Runtime |
| Retrofit 2 & Kotlinx Serialization Converter | 2.11.0 | Apache-2.0 | Runtime |
| JUnit 4 | 4.13.2 | EPL-1.0 | Test only |
| Coroutines Test & OkHttp MockWebServer | 1.9.0 / 4.12.0 | Apache-2.0 | Test only |
| AndroidX Room Testing | 2.6.1 | Apache-2.0 | Test only |
| Robolectric | 4.14.1 | MIT | Test only |
