# HelmLink v2.1

**Ultra-low-latency, hardened, self-hosted, end-to-end encrypted remote control** across your Windows PC, standalone Android app, and Web/Mobile PWA — at home over Wi-Fi **or from university/4G via Tailscale** — with **zero third-party servers, zero telemetry, and zero subscription limits**.

HelmLink streams your screen, mouse, keyboard, touch gestures, clipboard, files, and installed apps directly peer-to-peer over **WebRTC (DTLS/SRTP)** with every session cryptographically authenticated by **Ed25519 device keys** pinned locally on your devices.

---

## What's New in v2.1

- **University → Home Remote Access (Tailscale Mesh VPN):** Windows Control Center & server automatically detect your Tailscale IP (`100.64.0.0/10`) and expose a **Remote (Tailscale)** URL + QR button. Android saves both **Home Wi-Fi** and **Remote (Tailscale)** URLs with automatic failover & a 1-tap switcher!
- **Remote Power-On from University (Wake-on-LAN + Webhook):** Add an optional smart-plug / router WoL **Wake Webhook URL** inside Android Diagnostics so your **Wake** button turns your home laptop on from anywhere.
- **Adaptive `720p @ 60 fps` Ultra-Smooth Mode:** Hardware **H.264** SDP prioritization on both Android & Desktop, `scaleResolutionDownBy: 1.5` default (`1080p → 720p @ 60 fps`, `2.25×` faster encode/decode), with 1-tap presets for **Sharp 1080p**, **Smooth 720p**, and **Fast 480p**.
- **True Full-Screen / Immersive Mode (PC & Mobile):** Android hides both HelmLink bars and system status/navigation bars with a floating Exit button; Desktop Electron uses native `setFullScreen()` (`F11` or toolbar icon).
- **Rock-Solid Bluetooth SPP Fix:** Switched to standard Windows Serial Port Profile UUID (`00001101-...`), 3-tier RFCOMM fallback, dedicated background reader thread (fixes clipboard hangs), `60 Hz` coalesced drag queue (fixes touchpad stutter), and 1-tap **Reconnect**.

---

## What's New in v2.0

- **Zero-Config Wi-Fi Auto-Discovery (UDP `48080`):** Your phone automatically finds your PC on the LAN — even if your router changes its IP address after a reboot — with QR & manual URL as backups.
- **Bluetooth RFCOMM Companion Mode:** Built-in Windows Bluetooth listener & Android companion client for URL discovery when UDP is blocked, plus fallback trackpad, keyboard, and clipboard control when Wi-Fi is offline.
- **Ultra-Low-Latency Tuning (Both Directions):** Hardware-prioritized H.264, `contentHint = 'motion'`, `maintain-framerate` WebRTC encoding, zero-delay playout/jitter buffer hints, `1080p @ 60 fps` desktop capture cap, and `InputInjector` mouse-move coalescing with `60 Hz` Android pointer throttling.
- **Trackpad v2 (Android → PC):** Pinch-to-zoom (`1x`–`3x`), two-finger scroll, double-tap-and-hold drag, velocity-accelerated pointer movement, and a floating quick-action pill (`R-Clk`, `▲`, `▼`, `1x`).
- **Full Bi-Directional File Transfer:** Native Android `OpenDocument()` file picker streaming uploads to PC alongside disk-streamed downloads (zero full-file RAM buffering).
- **Wake-on-LAN & Power Controls:** Learned PC MAC addresses for 1-tap **Wake** from Android, plus **Lock**, **Sleep**, and **Restart** actions (with confirmation dialogs for Sleep/Restart).
- **Connection Health & Permissions Card:** One-tap Diagnostics screen inside Android showing live `/healthz` ping latency, Wi-Fi auto-discovery, Camera permission, Accessibility status, and background battery exemption.
- **Signed Release APK + One-Tap GitHub Releases:** Optimized, R8-shrunk, signed Release APK published directly to **Releases** (no ZIP extraction needed).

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
| **Hardened Transport & Endpoints** | WebSocket authentication uses first-frame JSON auth (URL `?token=` query strings are rejected), `/api/qr` is restricted to loopback (`127.0.0.1` / `::1`) with rate limiting, UDP discovery replies are rate-limited per IP, Bluetooth connections verify trusted `Device` tokens locally, strict CSP (`script-src 'self'`), and `/test` paths are blocked from static serving. |

---

## How to Use HelmLink (Beginner Guide)

### Step 1: Install HelmLink on Windows (No Commands Needed)

1. Download **`HelmLink-Setup-2.0.0-x64.exe`** from **[Releases](../../releases)** (or build it yourself using `installer/build-installer.ps1`).
2. Double-click the installer, accept the Windows UAC prompt, and follow the wizard (**Next → Accept → Choose Folder → Keep Firewall rules checked → Install → Finish**).
   - Setup automatically configures Windows Firewall rules for **TCP 8080** (server/WebSocket) and **UDP 48080** (auto-discovery).
3. Double-click the **HelmLink** icon on your Desktop.
   - **HelmLink Control Center v2.0** starts your local server, UDP discovery, and Bluetooth companion automatically, then opens **HelmLink Desktop**.
   - Wait for the green dot: **HelmLink is online**.
4. In **HelmLink Desktop**, click **Create account**, enter your name, email, and a strong password (10+ characters). Your first PC is trusted as your account's root device.

### Step 2: Install & Pair the Standalone Android App

1. Download **`HelmLink-2.0.0-android.apk`** directly from **[Releases](../../releases)** on your phone (no ZIP extraction needed!).
2. Tap the APK to install it (allow *Install unknown apps* if prompted).
3. Make sure your phone and PC are on the **same Wi-Fi network**.
4. Open **HelmLink** on your Android phone:
   - It automatically scans Wi-Fi for your PC — tap your PC card under **Found on Wi-Fi** (or tap **Scan QR** and scan the blue **QR** button in your PC Control Center).
   - Sign in with the **same email and password** you created on your PC.
5. Your phone displays an **8-digit security code** (e.g., `7767 8124`).
6. On your PC (inside **HelmLink Desktop**), click **Review & approve** on the yellow banner, confirm the 8-digit code matches, and click **Approve**.

### Step 3: Control Your PC from Your Phone (Android → PC)

1. Tap **Connect** next to your PC (or **Wake** if it's sleeping and Wake-on-LAN is enabled in your PC BIOS/NIC).
2. Click **Allow** on the approval popup on your PC screen.
3. Your PC screen streams live inside the Android app with an **E2EE** badge plus live **ms / fps** stats:
   - **Trackpad / Touch mode:** Drag to move, tap to click, long-press to right-click, double-tap & hold to drag, two fingers to scroll or pinch-zoom.
   - **Floating Pill (bottom-right):** One-tap `R-Clk`, `▲`, `▼`, and `1x` zoom reset.
   - **Bottom Toolbar:** Mode toggle, Keyboard, Special Keys & Power (`Lock`, `Sleep`, `Restart`), Clipboard (`Send`, `Paste`, `Fetch`), Files (browse, download & **Upload**), Apps, and **Quality/FPS** (`Sharp 60 fps`, `Balanced 30 fps`, `Data Saver 15 fps`).

### Step 4: (Optional) Control Your Phone from Your PC (PC → Android)

1. On your Android phone, toggle **Share this phone (PC → Android)** ON and grant Android's screen-capture permission.
2. *(Optional for remote taps & typing)* Tap **Enable Remote Touch (Accessibility)** and turn on **HelmLink Remote Touch**.
3. On your PC, click **Connect** next to your Android phone and tap **Allow** on your phone.

### Step 5: (Optional) Bluetooth Companion Mode

1. Pair your Android phone and Windows PC once in system Bluetooth settings.
2. In the HelmLink Android app, tap the **Bluetooth** icon in the top bar and select your PC.
3. It authenticates with your trusted HelmLink device token, auto-syncs your PC's Wi-Fi URL if UDP broadcast is blocked, and provides a fallback **Touchpad + Keyboard + Clipboard** panel when Wi-Fi is offline.

### Step 6: University / Away-from-Home Access (Tailscale + Wake Webhook)

1. Install free **Tailscale** on both your **home laptop** and your **Android phone**, and sign in to the same Tailscale account.
2. On your laptop, open **HelmLink Control Center** — your green **Remote (Tailscale)** address (`http://100.x.y.z:8080`) appears automatically!
3. On your phone, HelmLink automatically learns that Tailscale URL on Wi-Fi (or paste it inside **Health, Tailscale & Wake**). When you leave home, Android switches automatically to Tailscale so you can browse files, transfer folders, and control your laptop from university at direct peer-to-peer speed.
4. **To wake a sleeping/off laptop from university:** leave your laptop in Sleep (recommended) **or** enable *"Restore on AC Power"* in BIOS with a smart plug, and paste your smart-plug/router **Wake Webhook URL** inside **Health, Tailscale & Wake** on Android.

---

## Project Structure

```text
helmlink/
├── server/               # Hardened Node.js + Express + SQLite + WebSocket + UDP discovery server
│   ├── src/              # API, signaling hub, UDP LAN discovery, Ed25519/JWT/TOTP crypto, TURN helper
│   └── test/             # Security & live penetration test suites (security.test.js, pentest.test.js)
├── web/                  # Responsive Web/Mobile PWA client (also bundled into Desktop)
│   ├── js/               # Trust store (C-1), low-latency WebRTC session, viewer, touch/trackpad input
│   └── test/             # Chain-of-trust exploit regression tests (trust.test.mjs)
├── desktop/              # Hardened Electron Desktop Host + Controller
│   ├── src/              # Local DPAPI policy (C-2), IPC handlers, coalesced input/file/app/power hosts
│   └── test/             # Host security, policy, quota & input coalescing tests (host.test.js)
├── android/              # 100% Native Android app (Kotlin + Jetpack Compose + WebRTC + BouncyCastle)
│   └── app/src/          # Keystore SecureVault, LAN discovery, WoL, Bluetooth RFCOMM, Trackpad v2, tests
├── launcher/             # Windows One-Point GUI Launcher (WinForms + tray + QR + Bluetooth RFCOMM bridge)
├── installer/            # Windows UAC Setup Wizard, Uninstaller & single-EXE build script
├── deploy/               # Self-hosted Docker Compose + Caddy HTTPS + Coturn TURN configuration
└── .github/workflows/    # Automated Android unit tests, signed Release APK & GitHub Release publishing
```

---

## Developer Quick Start (Run from Source)

### 1. Start the Server
```powershell
cd server
npm install
npm start
```

### 2. Start the Desktop App (Host + Controller)
```powershell
cd desktop
npm install
npm run dev
```

### 3. Build the Windows One-Point Installer (`HelmLink-Setup-2.1.0-x64.exe`)
```powershell
powershell -ExecutionPolicy Bypass -File installer\build-installer.ps1
```

### 4. Run All Security & Unit Tests
```powershell
# All Server, Web Chain-of-Trust, Penetration, Discovery & Desktop Host tests
node --test web\test\trust.test.mjs desktop\test\host.test.js server\test\security.test.js server\test\pentest.test.js

# Android JVM security & Wake-on-LAN tests (runs automatically on GitHub Actions)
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

## License

Personal / Self-Hosted Edition. Built as an original clean-room implementation.
