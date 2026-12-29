# Live Translate v4 (Android / Kotlin / Jetpack Compose)

Floating real-time screen translation overlay with:
- Multi-script ML Kit OCR (Korean, Japanese, Chinese, Devanagari/Hindi, and Latin) selected dynamically from your source language
- Live status banner on the floating pill (`Scanning KO...`, `Downloading KO→EN pack...`, `Translated X blocks`)
- Primary `AccessibilityService` leaf-node extraction + on-demand `MediaProjection` OCR fallback
- 100% opaque rounded background pills with auto-sizing text
