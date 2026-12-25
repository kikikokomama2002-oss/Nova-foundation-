# NOVA v12.0 — Personal Sideloaded Android Build

**NOVA** is an Android AI assistant and autonomous device agent built with Kotlin, Jetpack Compose, Material 3, Room, WorkManager, Shizuku integration, and a cross-app UI automation engine.

## Application Identity

| Field | Value |
| --- | --- |
| App Name | `NOVA` |
| Application ID | `com.aistudio.novaai.kqvtxm` |
| Namespace | `com.example` |
| Version Code | `12` |
| Version Name | `12.0` |
| Min SDK | `24` (Android 7.0) |
| Compile / Target SDK | `37` (`android-37.0`) |
| Room Database Version | `10` |

> **Why GitHub Actions / sideloading?** Google AI Studio's Creator Program Personal Library rejects APKs that declare `android.permission.BIND_ACCESSIBILITY_SERVICE` with HTTP `403 Forbidden`. This repository preserves `NovaAccessibilityService` and its manifest declaration for personal sideloaded builds.

## What's Included

- Complete Kotlin/Compose source under `app/src/main/java/com/example/` (agents, tools, planner, synthesizer, Shizuku integration, cross-app execution engine, UI automation engine, Room DB v10 & schema migrations, WorkManager scheduler, encrypted on-device provider credentials).
- `AndroidManifest.xml` with `NovaAccessibilityService` registered (`BIND_ACCESSIBILITY_SERVICE`, `@xml/nova_accessibility_service`).
- Accessibility Service XML config at `app/src/main/res/xml/nova_accessibility_service.xml`.
- Truthful runtime reporting via `AccessibilityUiAutomationBridge`, `NovaAccessibilityService`, `SystemPermissionRepository`, `SettingsScreen`, and `PermissionsScreen` (distinguishes registered, enabled in Settings, binder connected, and UI automation available).
- Gradle wrapper (`gradlew`, `gradle/wrapper/gradle-wrapper.jar`, `gradle/wrapper/gradle-wrapper.properties` using Gradle `9.3.1`), version catalog (`gradle/libs.versions.toml` with AGP `9.1.1` / Kotlin `2.4.21`), and root/module build files.
- Unit & Robolectric test suites under `app/src/test/java/com/example/`.
- GitHub Actions workflow at `.github/workflows/android-build.yml`.

## Independent Build with GitHub Actions

1. Create a new GitHub repository (private or public).
2. Extract this ZIP and push the project contents to the repository root (ensure hidden files `.github/workflows/android-build.yml`, `.gitignore`, and `.env.example` are included).
3. Go to the **Actions** tab in GitHub.
   - Pushing to `main` or `master` automatically triggers **Android Debug Build**.
   - You can also trigger it manually via **Actions → Android Debug Build → Run workflow**.
4. When the workflow succeeds, download **`NOVA-v12.0-debug-apk`** from the run's **Artifacts** section and extract `app-debug.apk`.
5. Unit test results are uploaded separately as **`NOVA-v12.0-test-reports`**.

### Signing & Installing Updates Without Conflicts

`app/build.gradle.kts` preserves the original AI Studio `signingConfigs`:
- **`debugConfig`** expects `${rootDir}/debug.keystore` (store/key password `android`, alias `androiddebugkey`). Because signing keys are intentionally excluded from this archive, the GitHub Actions workflow automatically creates an ephemeral `debug.keystore` during CI if none is provided.
- **Installing over an existing NOVA app:** Android rejects APK updates signed by a different key (`"App not installed"`). If you previously installed NOVA from AI Studio or a different keystore:
  - Either **uninstall** the previous NOVA first before installing the GitHub-built APK (note: uninstalling clears local app data), **or**
  - Add your own base64-encoded debug keystore as a GitHub Repository Secret named **`DEBUG_KEYSTORE_BASE64`** (using alias `androiddebugkey` and password `android`). Future GitHub Actions builds will then sign with the same key and update in place.
- **`release`** signing reads `KEYSTORE_PATH` (default `my-upload-key.jks`), `STORE_PASSWORD`, `KEY_PASSWORD`, and alias `upload`.

## Local Build Requirements

- **JDK:** 21 (Temurin recommended; `compileOptions` targets Java 11 bytecode)
- **Gradle:** 9.3.1 (via `./gradlew`)
- **Android SDK:** `platform-tools`, `build-tools;36.0.0` (and `37.0.0` when available), `platforms;android-37.0`
- **Debug keystore:** Generate `debug.keystore` in the project root before running `./gradlew :app:assembleDebug` if one is not present:
  ```bash
  keytool -genkeypair -v -keystore debug.keystore -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
  ```
- **Windows note:** Only the Unix `gradlew` shell script is included in this archive. On Windows, open the project in Android Studio, run via WSL/Git Bash, or regenerate `gradlew.bat` using a local Gradle installation (`gradle wrapper`).

## Optional Secrets & Config

- **`.env` / `GEMINI_API_KEY`:** Not required for building or running NOVA. `.env.example` keeps `GEMINI_API_KEY` commented out, and no source code references `BuildConfig.GEMINI_API_KEY`. Users configure AI provider API keys directly inside NOVA's **AI Models** screen (stored encrypted on-device via Android Keystore).
- **`google-services.json`:** Not required. `app/build.gradle.kts` sets `missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN` and `gradle.properties` enables `googleServices.missing.passthrough=true`.

## Accessibility Service & Android 13+ Restricted Settings

`NovaAccessibilityService` is declared in `app/src/main/AndroidManifest.xml` with `android.permission.BIND_ACCESSIBILITY_SERVICE`, `android:exported="false"`, label **`NOVA UI Automation`**, and metadata `@xml/nova_accessibility_service`. It is **disabled by default** until you turn it on manually.

### Enabling on Android 13+ (Sideloaded APKs)

Starting in Android 13, sideloaded APKs trigger **Restricted Settings**, which grays out the Accessibility toggle and shows *"Restricted setting — For your security, this setting is currently unavailable."*

To enable **NOVA UI Automation** on Android 13+:
1. Install `app-debug.apk`.
2. Open **Android Settings → Accessibility → Installed apps → NOVA UI Automation** (try tapping the toggle once if Android requires the restricted prompt to appear first).
3. Open **Android Settings → Apps → NOVA → ⋮ (top-right menu) → Allow restricted settings**, and authenticate with your PIN/biometric.
   - *(On some OEM skins like Samsung One UI, the menu appears at the top right of App Info only after the restricted prompt was triggered.)*
4. Return to **Settings → Accessibility → Installed apps → NOVA UI Automation** and turn it **On**.
5. Open **NOVA → Settings → Accessibility & UI Automation** and tap **Refresh** to confirm all four states report live status (`Service registered`, `Accessibility permission`, `Service connected`, `UI Automation`).

### Known Platform Limitations

- Apps protected by `FLAG_SECURE`, custom OpenGL/Canvas UIs, or non-accessible WebViews may restrict or hide `AccessibilityNodeInfo` trees.
- Android may occasionally drop the Accessibility binder after background kills or updates; toggling the service off/on in Android Settings restores it.
- Sensitive actions (sending messages, payments, destructive changes) still enforce user confirmation.
- `QUERY_ALL_PACKAGES`, `MANAGE_EXTERNAL_STORAGE`, `READ_EXTERNAL_STORAGE`, `READ_MEDIA_*`, and `BIND_NOTIFICATION_LISTENER_SERVICE` are intentionally **not** declared.

## Excluded from This Archive

For security and cleanliness, the following are excluded from the ZIP:
- Generated build artifacts & caches (`build/`, `app/build/`, `.gradle/`, `.kotlin/`, `.build-outputs/`)
- Private signing keys & exports (`debug.keystore`, `debug.keystore.base64`, `my-upload-key.jks`)
- Local environment files (`local.properties`, `.env`)
- Platform/workspace metadata (`.aistudio/`, `public/assets/aistudio/`, `.git/`)

## Verification Note

Automated build and Robolectric/JVM unit tests run in headless Linux without an Android emulator or physical device. Physical-device behavior (including live Android Accessibility binder binding, OEM Restricted Settings flows, and Shizuku Wireless Debugging) has **not** been verified on a real handset by these automated checks.
