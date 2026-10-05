<div align="center">
  <h1>🌐 MeshAid</h1>
  <p><b>Zero-Infrastructure Decentralized Emergency Mesh Network</b></p>
  <p>
    <img src="https://img.shields.io/badge/Android-Jetpack%20Compose-3DDC84?style=for-the-badge&logo=android" alt="Android" />
    <img src="https://img.shields.io/badge/Kotlin-Coroutines%20%26%20Room-7F52FF?style=for-the-badge&logo=kotlin" alt="Kotlin" />
    <img src="https://img.shields.io/badge/Network-BLE%20Extended%20Advertising-0082FC?style=for-the-badge&logo=bluetooth" alt="Bluetooth" />
    <img src="https://img.shields.io/badge/Cryptography-Ed25519-FF4154?style=for-the-badge" alt="Security" />
  </p>
</div>

<br/>

> **MeshAid** is a highly resilient, peer-to-peer Android communication protocol designed for disaster scenarios where traditional cellular infrastructure has collapsed. By leveraging Bluetooth Low Energy (BLE) Extended Advertising, MeshAid turns every smartphone into a secure, floating relay node to propagate emergency SOS broadcasts across vast physical distances.

---

## 🏗 System Topology & Architecture

MeshAid operates entirely offline, utilizing a localized gossip protocol. When a device broadcasts a packet, surrounding nodes verify the cryptographic signature and blindly re-broadcast it, creating a self-healing mesh that routes around physical dead zones.

| Layer | Technology | Responsibility |
| :--- | :--- | :--- |
| **Presentation** | `Jetpack Compose` | Reactive UI state, live node discovery rendering, and SOS dispatch mapping. |
| **Local State** | `Room SQLite` | Persistence of seen-packet hashes to prevent infinite broadcast loops (Broadcast Storms). |
| **Concurrency** | `Kotlin Coroutines` | Background `Dispatchers.IO` threading for non-blocking packet cryptographic verification. |
| **Physical Bridge**| `Android BLE APIs` | Connectionless Extended Advertising payload transmission (no pairing required). |

---

## 🚀 Core Features

* 📡 **Zero-Pairing Propagation:** Utilizes BLE Extended Advertising to broadcast packets without requiring users to manually pair their Bluetooth devices.
* 🔐 **Ed25519 Signature Verification:** Every packet is cryptographically signed. Malicious nodes attempting to spoof or alter emergency broadcasts are automatically dropped by the network.
* 🛡️ **Broadcast Storm Mitigation:** Local SQLite registries maintain packet hashes, ensuring devices only relay new messages and do not choke the radio spectrum with infinite loops.
* 🔋 **Aggressive Battery Optimization:** Background scanning duty cycles are throttled using Android `WorkManager` APIs to preserve battery life in grid-down scenarios.

---

## ⚙️ Testbed Deployment Protocol

Deploying MeshAid requires at least **two physical Android devices** (Android 8.0+, Android 12+ recommended for Extended Advertising support). *Note: Android Emulators cannot simulate BLE radio hardware.*

```bash
# 1. Clone the repository
git clone [https://github.com/Dannyo6/MeshAid.git](https://github.com/Dannyo6/MeshAid.git)
cd MeshAid

# 2. Build the Debug APK using Gradle
./gradlew assembleDebug

# 3. Install on connected physical devices via ADB
adb install app/build/outputs/apk/debug/app-debug.apk
```
