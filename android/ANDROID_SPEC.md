# TallyZero Android App — Phase 2 Specification (v1.0.0)

## 1. Overview & Clean-Room Statement
TallyZero for Android is an original, self-hostable zero-based budgeting client built in Kotlin and Jetpack Compose (MVVM). It talks exclusively to the TallyZero Phase 1 versioned REST API (`/api/v1`) and shares no code, assets, or branding with any third-party budgeting product.

## 2. Architecture
- **UI:** Jetpack Compose + Material 3, supporting Light, Dark, and System themes matching TallyZero's editorial ledger palette.
- **State Management:** Unidirectional data flow with `ViewModel` + `StateFlow`.
- **Networking:** OkHttp 4 + Retrofit 2 + `kotlinx.serialization`.
  - `DynamicBaseUrlInterceptor` rewrites the host/scheme/port dynamically from `ServerConfigStore` (default `https://budget.example.com`), so changing servers takes effect immediately.
  - `AuthHeaderInterceptor` attaches `Authorization: Bearer <access_token>`.
  - `TokenRefreshAuthenticator` performs synchronized single-flight refresh against `POST /api/v1/auth/refresh` on `401`, persists rotated access & refresh tokens, retries once, and clears local session state if refresh fails.
- **Security:**
  - Tokens are encrypted at rest with `AES/GCM/NoPadding` (256-bit key in `AndroidKeyStore`) and stored as Base64 ciphertext in Jetpack DataStore Preferences.
  - `network_security_config.xml` enforces HTTPS with system CAs by default and permits cleartext only for local loopback/emulator addresses (`localhost`, `127.0.0.1`, `10.0.2.2`).
  - `android:allowBackup="false"` prevents unencrypted cloud backups of local data.
  - `FileProvider` (`${applicationId}.fileprovider`) grants temporary read-only `content://` URIs strictly for exported files in `cacheDir/exports/`.

## 3. Data Model & Offline Sync
- **Money representation:** Every monetary value is stored and computed as integer cents (`Long`), never floating point.
- **Local Cache (Room):** 8 tables mirroring monthly budgets, category groups, line items, transactions, transaction splits, recurring bills, sync state, and a FIFO offline mutation outbox.
- **Incremental Sync:** Replays queued outbox mutations, pulls deltas via `GET /api/v1/sync/changes?since_seq=<seq>`, runs periodic WorkManager sync, and surfaces `409`/`412` edit conflicts with explicit **Keep Server** / **Retry Mine** actions.

## 4. Milestone Status (Complete — v1.0.0)
- **M1 (Done):** Toolchain (JDK 17 + Android SDK 35), adaptive icon, Light/Dark/System theme, server address config + `/api/v1/health`, Auth + TOTP 2FA + Android Keystore encrypted token storage, shell navigation.
- **M2 (Done):** Room database (integer cents) + incremental `/api/v1/sync/changes` sync engine, WorkManager periodic sync, conflict handling, logout isolation.
- **M3 (Done):** Budget tab (Checking Balance + Match Bank Available, Left to Budget, Planned/Actual/Remaining toggle, collapsible groups, inline edits, Organize mode, Budget Actions, Item Transactions).
- **M4 (Done):** Transactions ledger (defaults to active budgeting month with Selected Month / All Months toggle, search/filters, Pending/Transfer badges, multi-line split editor) + Recurring Bills & Sinking Funds tab.
- **M5 (Done):** Reports tab (Spending by Category, Month-over-Month trend, 1-tap Copy for AI & native Share exports for CSV/Markdown), Settings polish (SimpleFIN Bank Sync status & Sync Bank Now, TOTP 2FA device list, inline conflict resolution), Fastlane/F-Droid metadata, README, full test pass, and final signed `v1.0.0` APK.

## 5. Permissive Dependencies
| Library | License | Scope |
|---|---|---|
| Kotlin & Kotlin Coroutines | Apache-2.0 | Runtime |
| kotlinx.serialization | Apache-2.0 | Runtime |
| AndroidX Core, Activity, Lifecycle, Navigation, DataStore, Room (KSP), WorkManager | Apache-2.0 | Runtime |
| Jetpack Compose & Material 3 | Apache-2.0 | Runtime |
| OkHttp 4 & Retrofit 2 | Apache-2.0 | Runtime |
| JUnit 4 | EPL-1.0 | Test only |
| Coroutines Test, MockWebServer, Room Testing | Apache-2.0 | Test only |
| Robolectric | MIT | Test only |
