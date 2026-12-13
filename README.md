<div align="center">

# LifeLine

### Post-quantum encrypted communication when infrastructure disappears.

**No internet. No SIM. No cell tower. Quantum-resistant by default.**

[![Download APK](https://img.shields.io/badge/Download-APK-brightgreen?style=for-the-badge&logo=android)](https://github.com/code-ek/LifeLine/releases/download/v1.0.0/LifeLine.apk)
[![License](https://img.shields.io/badge/License-Open%20Source-blue?style=for-the-badge)](LICENSE)
[![Android](https://img.shields.io/badge/Platform-Android%208.0+-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com)

</div>

## The Problem

When disaster strikes (an earthquake, a hurricane, a conflict, or an infrastructure collapse), conventional communication is often the first thing to fail. Cell towers go down. Internet disappears. Power grids fail. At the same time, encrypted traffic captured in high-risk environments can be stored and decrypted years later once cryptographically relevant quantum computers arrive.

People are left unable to call for help, find their families, or coordinate rescue safely.

**LifeLine exists because communication should not depend on infrastructure that can disappear, and it should stay private long after the crisis ends.**

## The Solution

LifeLine turns nearby phones into a decentralized, post-quantum encrypted mesh network using **Bluetooth Low Energy**. Phones establish hybrid `X25519 + ML-KEM-768` Noise sessions directly with each other and relay messages onward so your message can reach people far beyond a single connection's range.

```
Phone A  →  Phone B  →  Phone C  →  Phone D
```

Every phone becomes a relay. The more people who have LifeLine, the further messages can travel. No servers. No cloud. No internet required.

## Post-Quantum Baseline (`X25519 + ML-KEM-768`)

LifeLine defaults to **Hybrid Post-Quantum Noise** (`Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256`), combining classical elliptic-curve Diffie-Hellman (**X25519**) with NIST FIPS 203 **ML-KEM-768** via BouncyCastle 1.85. An attacker would have to break both primitives to compromise forward secrecy.

| Layer | Implementation |
|-------|----------------|
| Handshake | `Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256` |
| Wire Footprint | Msg 1: `1,216 B`, Msg 2: `1,184 B`, Msg 3: `64 B` (+ 4-byte `PQ` suite header, fragmented over BLE GATT) |
| Downgrade Defense | Cryptographic prologue binding (`LifeLine-PQ-v2`) + per-peer PQ pinning |
| Channels & Identity | PBKDF2 + constant-time commitments, AES-256-GCM (fresh 12-byte random IVs), Ed25519 identities |
| Session Hardening | 64-bit replay window, bidirectional rekeying, SHA-256 handshake dedup, ephemeral key zeroization |

## Features

### Post-Quantum Mesh Chat
Send messages to anyone on the mesh. Group chat broadcasts to everyone nearby. Private chats use hybrid post-quantum end-to-end encryption (`Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256`) by default. Messages hop phone-to-phone to extend range.

### Emergency SOS
One-tap emergency alerts with GPS coordinates. Categorized by type — Medical, Fire, Trapped, Violence. Alerts propagate across the entire mesh automatically, reaching people you couldn't reach alone.

### Offline Maps
Download maps while you have internet. Navigate and locate other mesh users when connectivity is gone.

### Live Translation
Real-time offline translation between languages. Speak into your phone, the other person hears it in theirs. When a disaster crosses borders, language shouldn't be the reason someone doesn't get help.

### AI Assistant
On-device AI providing first-aid guidance, survival instructions, and emotional support — completely offline. Ask *"Someone is unconscious, what do I do?"* and get actionable medical guidance immediately.

## How It Works

LifeLine's mesh networking layer uses **Bluetooth Low Energy** to create a decentralized network between Android devices.

- **Peer Discovery** — BLE advertising and scanning to find nearby devices
- **Multi-Hop Relay** — Messages travel through intermediate devices to extend range
- **Store-and-Forward** — Devices hold messages for peers not currently reachable
- **Deduplication** — Prevents broadcast storms as messages propagate
- **Fragmentation** — Large messages split to fit BLE limits, reassembled on arrival

### Security

Privacy is not optional in emergencies. LifeLine's default session protocol is **Hybrid Post-Quantum Noise** (`Noise_XXhfs_25519+MLKEM768_ChaChaPoly_SHA256`), combining classical **X25519** with NIST FIPS 203 **ML-KEM-768** (via BouncyCastle 1.85) to defend against Harvest Now, Decrypt Later attacks.

- **Hybrid post-quantum key exchange**: `X25519 + ML-KEM-768` with `ChaCha20-Poly1305` and `SHA-256` (Msg 1: `1,216 B`, Msg 2: `1,184 B`, Msg 3: `64 B`, transparently fragmented over BLE GATT)
- **Downgrade protection**: Cryptographic prologue binding (`LifeLine-PQ-v2`) plus per-peer PQ pinning that rejects classical downgrade attempts
- **Channel encryption and identity**: PBKDF2 + constant-time commitment verification, AES-256-GCM with fresh 12-byte random IVs, and Ed25519 device identities
- **Session hardening**: 64-bit sliding-window replay protection, bidirectional rekeying counters, SHA-256 handshake deduplication, and immediate ephemeral key zeroization
- **QR code pairing**: Secure private channels with no server or certificate authority needed

### On-Device Intelligence

- **AI Assistant** powered by MediaPipe with Gemma LLM — runs entirely on-device
- **Translation** via ML Kit with downloadable offline language packs
- **Speech recognition and TTS** for hands-free operation
- **First-aid knowledge base** as instant fallback while the LLM loads

## Tech Stack

| Layer | Technology |
|-------|-----------|
| Language | Kotlin, Java (Noise protocol core) |
| UI | Jetpack Compose |
| Networking | Bluetooth Low Energy (GATT), Offline APK Hotspot Server |
| Cryptography | Hybrid PQNoise (`XXhfs_25519+MLKEM768_ChaChaPoly_SHA256`), BouncyCastle 1.85 (FIPS 203 ML-KEM-768), AES-256-GCM, Ed25519 |
| AI | MediaPipe, Gemma |
| Translation | ML Kit |
| Maps | MapLibre |
| QR Codes | ZXing, ML Kit Barcode |
| Camera | Android CameraX |

## Getting Started

### Prerequisites

- Android 8.0 (API 26) or higher
- Bluetooth Low Energy support
- Location permission (required for BLE scanning)

### Install

**Option 1:** Download the APK directly

[![Download APK](https://img.shields.io/badge/Download-LifeLine.apk-brightgreen?style=flat-square&logo=android)](https://github.com/code-ek/LifeLine/releases/download/v1.0.0/LifeLine.apk)

**Option 2:** Build from source

```bash
git clone https://github.com/code-ek/LifeLine.git
cd LifeLine
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

The APK will be at `app/build/outputs/apk/debug/`

### First Launch

1. Open LifeLine and grant Bluetooth + Location permissions
2. Your device automatically starts discovering nearby LifeLine users
3. Use **Chat** to message, **SOS** for emergencies, **Map** for navigation, **Translate** for language barriers, **Helper** for AI guidance
4. While you still have internet: download offline maps and translation language packs for your region

## Why LifeLine Exists

LifeLine isn't designed for one specific emergency. It's designed for the pattern that keeps repeating:

- Natural disasters
- Search and rescue operations
- Remote expeditions
- Communications blackouts
- Humanitarian crises
- Conflict zones where infrastructure has been destroyed

The situation changes every time, but the problem is always the same: **people need to communicate, and the systems they depend on aren't there.**

## Roadmap

- **Wi-Fi Aware (NAN) and Wi-Fi Direct** alongside Bluetooth for greater range and bandwidth
- **Ultra-low-bitrate voice and image relay** across the mesh (Opus DRED / Codec 2)
- **Managed flooding and DTN store-and-forward sync** to cut congestion and improve delayed delivery
- **Post-quantum continuous ratcheting** (SPQR-style post-compromise security for long-lived offline sessions)
- **iOS version** so more phones on the mesh means messages travel further
- **Emergency service integration** so queued SOS alerts auto-forward when any mesh node reconnects
- **Play Store and App Store** distribution

## Open Source, Forever

LifeLine is and will remain **free and open source under the MIT License**. No paywalls. No subscriptions. No premium tiers.

Emergency communication is not a product — it's a right.

The full source code is publicly available so anyone, anywhere, can use it, audit it, improve it, and build on it.

## Contributing

Contributions are welcome. Whether it's bug fixes, new features, translations, or documentation — every contribution helps make emergency communication more accessible.

1. Fork the repository
2. Create your feature branch (`git checkout -b feature/your-feature`)
3. Commit your changes
4. Push to the branch
5. Open a Pull Request

---

<div align="center">

**If LifeLine ever helps even one person get the help they need, then building it was worth it.**


</div>
