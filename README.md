# HelmLink

**Hardened, Self-Hosted, End-to-End Encrypted Remote Control** across your Windows PC, standalone Android app, and Web/Mobile PWA — with **zero third-party servers, zero telemetry, and zero subscription limits**.

HelmLink streams your screen, mouse, keyboard, touch gestures, clipboard, files, and installed apps directly peer-to-peer over **WebRTC (DTLS/SRTP)** with every session cryptographically authenticated by **Ed25519 device keys** pinned locally on your devices.

---

## Features

- **Windows Desktop Host + Controller** (`desktop/`): Electron app with multi-monitor switching, hardware input injection, clipboard text/image sync, file browser + drag-and-drop transfer, installed app launcher, remote screen lock, and an always-on-top active-session banner.
- **One-Point Windows GUI Launcher & Setup Wizard** (`launcher/`, `installer/`): Install with a single Setup Wizard (`HelmLink-Setup-1.0.0-x64.exe`) that bundles Node.js, the server, the web UI, and the desktop app — launch everything from one desktop shortcut with zero terminal commands, plus a built-in **QR** code popup for instant phone pairing.
- **Standalone Native Android App** (`android/`): 100% native Kotlin + Jetpack Compose + WebRTC + BouncyCastle Ed25519 (no browser or WebView). Works natively over local Wi-Fi HTTP or remote HTTPS with zero Chrome flags, includes offline QR scanner pairing, Android → PC control (trackpad, direct touch, keyboard, special keys, clipboard, files, apps), and optional PC → Android screen sharing (`MediaProjection` + clean `AccessibilityService`).
- **Web / Mobile PWA Client** (`web/`): Responsive browser client served directly by your self-hosted server.
- **Self-Hosted Signaling & Auth Server** (`server/`, `deploy/`): Lightweight Node.js + SQLite server with Argon2/scrypt password hashing, TOTP 2FA + recovery codes, rate limiting, strict security headers, and optional Docker + Coturn TURN relay deployment.

---

## Security Architecture

HelmLink is engineered around zero-trust principles so that even a compromised signaling server cannot hijack your devices:

| Protection | How HelmLink Enforces It |
|---|---|
| **Root-Locked Ed25519 Chain of Trust** | Every device generates an Ed25519 keypair stored in OS-encrypted storage (Windows DPAPI / Android Keystore). The first device is locked locally as `rootId`; secondary devices must be cryptographically endorsed by an already-trusted device via 8-digit out-of-band pairing code verification. A rogue server cannot inject fake unendorsed devices. |
| **Local OS-Vault Host Policy** | `allowControl` and `requireApproval` (safe default: **ON**) are stored and enforced locally on the host device. Even if the server is compromised and flips flags remotely, the host obeys only its local vault. |
| **Server Pin-Wipe Resistance** | Server WebSocket close codes (`4001` / `4003`) never erase locally pinned peer keys, preventing forced TOFU downgrades. |
| **Signed WebRTC DTLS Handshake** | Both peers sign their WebRTC SDP DTLS fingerprints with their Ed25519 identity key and verify the signature against their local trust store before accepting video, input, or file channels, displaying a matching 6-digit E2EE link code. |
| **Immediate Token Revocation** | JWTs embed `token_version`. Changing your password or disabling 2FA immediately invalidates all prior access and refresh tokens, with an option to revoke all other devices. |
| **Safe File Transfers & Open Policy** | `fs.open` blocks direct execution of binaries/scripts (`.exe`, `.bat`, `.ps1`, `.msi`, `.sh`, etc.); Android downloads and uploads use `SafePaths` canonical confinement + disk streaming (`256 MB` cap); Desktop enforces `2 GB` upload caps and per-session handle quotas. |
| **Hardened Transport & Endpoints** | WebSocket authentication uses first-frame JSON auth (URL `?token=` query strings are rejected), `/api/qr` is restricted to loopback (`127.0.0.1` / `::1`) with rate limiting, strict CSP (`script-src 'self'`), and `/test` paths are blocked from static serving. |

---

## How to Use HelmLink (Beginner Guide)

### Step 1: Install HelmLink on Windows (No Commands Needed)

1. Download **`HelmLink-Setup-1.0.0-x64.exe`** from the **[Releases](../../releases)** page (or build it yourself using `installer/build-installer.ps1`).
2. Double-click the installer, accept the Windows UAC prompt, and follow the wizard (**Next → Accept → Choose Folder → Select Firewall Rule → Install → Finish**).
3. Double-click the **HelmLink** icon on your Desktop.
   - The **HelmLink Control Center** starts your local server automatically on port `8080` and opens the **HelmLink Desktop** app.
   - The status indicator turns green: **HelmLink is online**.
4. In the **HelmLink Desktop** window, click **Create account**, enter your name, email, and a strong password (10+ characters).
   - Your first PC is automatically trusted as your account's root device.

### Step 2: Install & Pair the Standalone Android App

1. Download **`HelmLink-1.0.0-android.apk`** from **[Actions](../../actions)** (click the latest **Build HelmLink Android APK** run → **Artifacts → HelmLink-Android-APK**) or from **[Releases](../../releases)**.
2. Copy the APK to your Android phone and tap it to install (allow *Install unknown apps* if prompted).
3. Make sure your phone and PC are on the **same Wi-Fi network**.
4. On your PC, open **HelmLink Control Center** and click the blue **QR** button next to *Phone on Wi-Fi*.
5. Open the **HelmLink** app on your Android phone:
   - Tap **Scan QR Code from PC Control Center** and scan the QR code on your PC screen (your PC's LAN URL fills in automatically).
   - Sign in with the **same email and password** you created on your PC.
6. Your phone will display an **8-digit security code** (e.g., `7767 8124`).
7. On your PC (inside the HelmLink Desktop app), open the **Devices** tab, click **Review** on the yellow *awaiting approval* banner, confirm the 8-digit code matches your phone, and click **Approve**.

### Step 3: Control Your PC from Your Phone (Android → PC)

1. Once approved, your PC appears under **Your devices** on your phone as **Online**.
2. Tap **Connect** next to your PC.
3. Click **Allow** on the approval popup on your PC screen.
4. Your PC screen appears live inside the Android app with an **E2EE verified** badge:
   - **Trackpad / Touch mode** (bottom bar): Drag to move the mouse, tap to click, long-press to right-click.
   - **Keyboard / Special Keys / Clipboard / Files / Apps**: Use the bottom toolbar to type, press `Alt+Tab` / `Start` / `Lock PC`, sync clipboards, browse & download files, or launch installed PC apps.

### Step 4: (Optional) Control Your Phone from Your PC (PC → Android)

1. On your Android phone, open the HelmLink app and toggle **Share this phone (PC → Android)** ON, then grant Android's screen-capture permission.
2. *(Optional for remote taps & typing)* Tap **Enable Remote Touch (Accessibility)** and enable **HelmLink Remote Touch** in Android Accessibility settings.
3. On your PC, click **Connect** next to your Android phone and tap **Allow** on your phone.

> **Tip (Web/PWA Fallback):** You can also open `http://localhost:8080` on your PC or `http://<YOUR-PC-IP>:8080` in a browser on another computer at any time.

---

## Project Structure

```text
helmlink/
├── server/               # Hardened Node.js + Express + SQLite + WebSocket signaling server
│   ├── src/              # API, signaling hub, Ed25519/JWT/TOTP crypto, rate limits, TURN helper
│   └── test/             # Security & live penetration test suites (security.test.js, pentest.test.js)
├── web/                  # Responsive Web/Mobile PWA client (also bundled into Desktop)
│   ├── js/               # Trust store (C-1), WebRTC session, viewer, touch/trackpad input
│   └── test/             # Chain-of-trust exploit regression tests (trust.test.mjs)
├── desktop/              # Hardened Electron Desktop Host + Controller
│   ├── src/              # Local DPAPI policy (C-2), IPC handlers, file/app/input hosts
│   └── test/             # Host security, policy & file transfer quota tests (host.test.js)
├── android/              # 100% Native Android app (Kotlin + Jetpack Compose + WebRTC + BouncyCastle)
│   └── app/src/          # Keystore SecureVault, Ed25519, MediaProjection host, Accessibility input, tests
├── launcher/             # Windows One-Point GUI Launcher (C# WinForms + system tray + QR viewer)
├── installer/            # Windows UAC Setup Wizard, Uninstaller & single-EXE build script
├── deploy/               # Self-hosted Docker Compose + Caddy HTTPS + Coturn TURN configuration
└── .github/workflows/    # Automated Android unit tests & APK build workflow
```

---

## Developer Quick Start (Run from Source)

### Prerequisites
- **Node.js 22+** (uses built-in `node:sqlite`)
- **Windows .NET Framework 4.x** (built into Windows, only needed if rebuilding the `.exe` launcher/installer)
- **JDK 17 + Android SDK** (optional — GitHub Actions automatically builds the Android APK)

### 1. Start the Server
```powershell
cd server
npm install
npm start
```
The server starts on `http://localhost:8080` and serves the Web/PWA UI.

### 2. Start the Desktop App (Host + Controller)
```powershell
cd desktop
npm install
npm run dev
```

### 3. Build the Windows One-Point Installer (`HelmLink-Setup-1.0.0-x64.exe`)
```powershell
powershell -ExecutionPolicy Bypass -File installer\build-installer.ps1
```
Output: `dist/HelmLink-Setup-1.0.0-x64.exe` (self-contained installer bundling Node.js, server, web UI, Electron desktop app, One-Point Launcher, and Uninstaller).

### 4. Run All Security & Unit Tests
```powershell
# Run all 19 Server, Web Chain-of-Trust, Penetration & Desktop Host tests
node --test web\test\trust.test.mjs desktop\test\host.test.js server\test\security.test.js server\test\pentest.test.js

# Android JVM security tests (requires JDK 17 / Gradle or runs automatically on GitHub Actions)
cd android
gradle testDebugUnitTest
```

---

## Self-Hosted Internet Deployment (Docker + HTTPS + TURN)

To access your devices over the internet (outside your home Wi-Fi):

1. Copy `deploy/.env.example` to `deploy/.env`.
2. Fill in your `DOMAIN`, `PUBLIC_IP`, `JWT_SECRET`, `DATA_KEY`, and `TURN_SECRET`.
3. Launch the stack (Caddy automatic TLS + HelmLink Server + Coturn TURN relay):
   ```bash
   cd deploy
   docker compose up -d --build
   ```
4. Once your personal account is created, set `ALLOW_SIGNUP=false` in `deploy/.env` and restart the container.

---

## Troubleshooting

- **Phone cannot reach PC on Wi-Fi:** Ensure both devices are on the same Wi-Fi network (not Guest isolation) and that Windows Firewall allows inbound **TCP Port 8080** on Private networks (the Windows Setup Wizard configures this automatically).
- **Devices awaiting approval not appearing:** Click the refresh button in the **Devices** tab and confirm both devices are signed into the exact same account and server URL.
- **PC cannot tap/type on Android phone:** Enable **HelmLink Remote Touch** under *Android Settings → Accessibility* and toggle **Share this phone** ON in the HelmLink Android app.

---

## License

Personal / Self-Hosted Edition. Built as an original clean-room implementation.
