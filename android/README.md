# HelmLink Android (Standalone Native Kotlin App)

A 100% standalone native Android application (Jetpack Compose + WebRTC + BouncyCastle Ed25519 + Android Keystore) — **no browser or WebView required**, and works directly over local Wi-Fi `http://192.168.x.x:8080` or remote `https://` without any Chrome flags!

## Features
- **Two-way E2EE remote control (Android ↔ PC):**
  - Control your Windows/macOS/Linux PC from your Android phone (live WebRTC screen, trackpad & direct touch modes, keyboard, special keys, clipboard sync, file browser & downloads, remote app launcher).
  - Share & control your Android phone from your PC (`MediaProjection` foreground service + clean `AccessibilityService` touch/nav/text injection).
- **Hardened Security Model:**
  - Native **Ed25519** keys stored in Android Keystore (`EncryptedSharedPreferences`).
  - **Root-locked Chain of Trust (`TrustStore.kt`):** immune to malicious-server root injection (`C-1`) and server-forced pin wipes (`H-1`).
  - **Local Host Policy (`LocalPolicy.kt`):** explicit **"Share this phone"** switch + local **"Ask before each connection"** prompt ON by default (`C-2`).
- **One-Tap Server Pairing:** Scan the QR code directly from **HelmLink Control Center** on your Windows PC.

## How to Get the Installable `.apk` (No Android Studio Needed)

1. Push `C:\projects\helmlink` to a GitHub repository (private or public).
2. Open the **Actions** tab on GitHub → click **Build HelmLink Android APK** → **Run workflow**.
3. Wait ~2–3 minutes for GitHub Actions to run the security unit tests and compile the APK.
4. Download the **`HelmLink-Android-APK`** artifact (`HelmLink-1.0.0-android.apk`), copy it to your Android phone, and tap to install!

*(Or open `C:\projects\helmlink\android` directly in Android Studio and click **Build → Build APK(s)**.)*
