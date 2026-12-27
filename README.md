# Live Translate (Android / Kotlin / Jetpack Compose)

Floating real-time screen translation overlay using `AccessibilityService`, `MediaProjection` + ML Kit OCR fallback, ML Kit On-Device Translation with LRU caching, Hilt DI, and Jetpack DataStore.

## Build APK via GitHub Actions
1. Unzip this archive and upload its contents (keeping `.github/`, `gradle/`, `app/`, `settings.gradle.kts`, and `build.gradle.kts` at the repository root) to a GitHub repository.
2. Open the **Actions** tab and run **Build Live Translate APK**.
3. Download the `live-translate-debug-apk` artifact, extract `app-debug.apk`, and install it on your Android device.
