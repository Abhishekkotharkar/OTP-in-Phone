# 📱 Free OTP Gateway — Android SMS & OTP REST Server

<p align="center">
  <img src="images/banner.png" alt="Free OTP Gateway Banner" width="100%" />
</p>

<p align="center">
  <a href="release/Free-OTP-Gateway.apk">
    <img src="https://img.shields.io/badge/Download-Free--OTP--Gateway.apk-000000?style=for-the-badge&logo=android&logoColor=white" alt="Download APK" />
  </a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Android%207.0%2B%20(API%2024--35)-1E1E1E?style=flat-square&logo=android&logoColor=22C55E" />
  <img src="https://img.shields.io/badge/Language-Kotlin%202.0-1E1E1E?style=flat-square&logo=kotlin&logoColor=A78BFA" />
  <img src="https://img.shields.io/badge/UI-Dark%20Material%203-2563EB?style=flat-square" />
  <img src="https://img.shields.io/badge/License-MIT-1E1E1E?style=flat-square" />
  <img src="https://img.shields.io/badge/Version-1.6-2563EB?style=flat-square" />
</p>

---

## 📸 App Screenshots

<p align="center">
  <img src="images/app_overview.png" alt="Free OTP Gateway Overview" width="210" />
  &nbsp;&nbsp;
  <img src="images/sms_history.png" alt="Outbound SMS History" width="210" />
  &nbsp;&nbsp;
  <img src="images/dialog_test_api.png" alt="Test API Dialog" width="210" />
  &nbsp;&nbsp;
  <img src="images/dialog_setup_guide.png" alt="External Domain Setup Guide" width="210" />
</p>

---

## 🔄 How It Works

<p align="center">
  <img src="images/how_its_work.png" alt="How Free OTP Gateway Works" width="600" />
</p>

---

## 🌟 Overview

**Free OTP Gateway** turns any Android phone into a high-performance, private SMS gateway and OTP dispatch server. By running an embedded lightweight HTTP server (`NanoHTTPD`) directly on the device, you can send verification codes, transactional alerts, and two-factor authentication (2FA) SMS messages programmatically via standard JSON REST APIs or a built-in browser dashboard.

### Why Free OTP Gateway?

- 💸 **100% Free**: No expensive third-party SMS providers (Twilio, AWS SNS, Msg91). Uses your phone's existing cellular carrier plan and unlimited SMS packs.
- 🛡️ **Privacy by Design**: Requires **only** `SEND_SMS`. Unlike other tools, it **never** requests access to your personal inbox (`READ_SMS`), incoming texts (`RECEIVE_SMS`), contacts, or phone identity. Completely safe from Google Play Protect flags.
- 🎨 **Modern Material 3 UI**: Responsive interface with automatic light/dark theme adaptation, live message feed, active connection indicators, and 1-tap copy shortcuts.
- 🌐 **Embedded Web Dashboard**: Access a full dark-mode web console at `http://<device-ip>:8080/` from any laptop, desktop, or mobile device on your local Wi-Fi.
- 🔋 **24/7 Background Stability**: Equipped with Android foreground services, CPU `WakeLock`, high-performance `WifiLock`, and auto-restart on device reboot.

---

## 🚀 Quick Download & Install

1. Download the latest compiled release:
   👉 **[Download Free-OTP-Gateway.apk](release/Free-OTP-Gateway.apk)** (or [Free-OTP-Gateway-v1.6.apk](release/Free-OTP-Gateway-v1.6.apk))
2. Transfer or download the APK to your Android device and tap **Install**.
3. Launch **Free OTP Gateway** and grant SMS permissions.

### ⚠️ Android 13, 14 & 15 Setup (Restricted Settings)

Modern Android versions enforce extra security for sideloaded apps requesting SMS:
1. When prompted or if SMS access is restricted, open phone **Settings** ➔ **Apps** ➔ **Free OTP Gateway**.
2. Tap the **three dots (⋮)** in the top-right corner.
3. Tap **"Allow restricted settings"** (verify with fingerprint or PIN).
4. Go to **Permissions** ➔ **SMS** ➔ select **Allow**.
5. Return to the app — the server will automatically switch **Online**!

---

## 💻 Web Dashboard

Open your web browser and navigate to:
```text
http://<your-phone-ip>:8080/
```
*(Example: `http://192.168.1.38:8080/`)*

### Dashboard Capabilities
- **Manual SMS Dispatch**: Send a message for setup and diagnostics. For login OTPs, generate and verify codes in your application backend, then use this app only to deliver the SMS.
- **Backend integration guide**: See [BACKEND_OTP_INTEGRATION.md](BACKEND_OTP_INTEGRATION.md).

### Run the included OTP backend
The optional Python service generates OTPs, stores keyed digests in PostgreSQL (or SQLite for local development), applies expiry, attempt and rate limits, and asks the Android gateway to deliver the code. See [BACKEND_OTP_INTEGRATION.md](BACKEND_OTP_INTEGRATION.md) for setup, secrets and API calls. The Android app alone does not connect to a production database. Review [SECURITY.md](SECURITY.md) before a public deployment.
- **Instant Message Dispatch**: Send SMS directly from your browser.
- **Live Status Feed**: Automatically refreshes every 5 seconds to show delivery statuses (`PENDING`, `SENT`, `DELIVERED`, `FAILED`).
- **Code Snippets**: Copy-paste ready cURL, Python, and JavaScript snippets with your active IP and API key pre-filled.

---

## 📡 REST API Reference

All requests accept and return JSON. The default port is `8080`.

### Authentication
Authenticate requests using any of the following methods:
- **HTTP Header**: `X-API-Key: your_api_key_here`
- **Bearer Token**: `Authorization: Bearer your_api_key_here`

API keys in URL query parameters are rejected because URLs can appear in browser history and server logs. Use HTTPS for remote access; do not expose the phone's port directly to the public internet.

---

### 1. Send SMS / OTP
Send a message to a recipient. Your backend must generate, store and verify OTP codes; this gateway only delivers the message.

- **Method**: `POST`
- **Endpoint**: `/api/send`
- **Headers**: `Content-Type: application/json`, `X-API-Key: <your_key>`

#### Request Body:
```json
{
  "phone_number": "+918114963709",
  "message": "Your verification code is 492018."
}
```

#### Response:
```json
{
  "success": true,
  "message": "SMS queued for sending",
  "sms_id": 2,
  "status": "PENDING",
  "timestamp": 1795635854126
}
```

---

### 2. Check SMS Status
Check whether a message was sent or successfully delivered to the recipient's handset.

- **Method**: `GET`
- **Endpoint**: `/api/status?sms_id=<id>`
- **Headers**: `X-API-Key: <your_key>`

#### Response:
```json
{
  "success": true,
  "sms_id": 2,
  "phone_number": "+918114963709",
  "message": "Your verification code is 492018.",
  "status": "DELIVERED",
  "timestamp": 1795635854126,
  "delivery_timestamp": 1795635856659,
  "request_id": "656fe79f-e34b-45e6-bc0f-032b25bdabd7"
}
```

---

### 3. Retrieve Message History
Fetch historical outbound messages with optional limits.

- **Method**: `GET`
- **Endpoint**: `/api/history?limit=20`
- **Headers**: `X-API-Key: <your_key>`

---

### 4. Server Health & Info
Public healthcheck endpoint (no authentication required).

- **Method**: `GET`
- **Endpoint**: `/api/info`

#### Response:
```json
{
  "app_name": "Free OTP Gateway",
  "status": "active",
  "version": "1.3",
  "server_time": 1795635801582,
  "endpoints": ["/api/send", "/api/send-bulk", "/api/status", "/api/history", "/api/info"]
}
```

---

## 🛠️ Code Integration Examples

### cURL
```bash
curl -X POST http://192.168.1.38:8080/api/send \
  -H "Content-Type: application/json" \
  -H "X-API-Key: your_api_key_here" \
  -d '{
    "phone_number": "+918114963709",
    "message": "Your OTP is 593814"
  }'
```

### Python
```python
import requests

url = "http://192.168.1.38:8080/api/send"
headers = {
    "Content-Type": "application/json",
    "X-API-Key": "your_api_key_here"
}
payload = {
    "phone_number": "+918114963709",
    "message": "Your OTP is 593814"
}

response = requests.post(url, headers=headers, json=payload)
print(response.json())
```

### Node.js / JavaScript
```javascript
const response = await fetch("http://192.168.1.38:8080/api/send", {
  method: "POST",
  headers: {
    "Content-Type": "application/json",
    "X-API-Key": "your_api_key_here"
  },
  body: JSON.stringify({
    phone_number: "+918114963709",
    message: "Your OTP is 593814"
  })
});

const data = await response.json();
console.log(data);
```

### PHP
```php
<?php
$curl = curl_init();
curl_setopt_array($curl, [
    CURLOPT_URL => "http://192.168.1.38:8080/api/send",
    CURLOPT_RETURNTRANSFER => true,
    CURLOPT_POST => true,
    CURLOPT_POSTFIELDS => json_encode([
        "phone_number" => "+918114963709",
        "message" => "Your OTP is 593814"
    ]),
    CURLOPT_HTTPHEADER => [
        "Content-Type: application/json",
        "X-API-Key: your_api_key_here"
    ],
]);
$response = curl_exec($curl);
curl_close($curl);
echo $response;
?>
```

---

## 🌐 Remote Access (Private Networks Only)

Do not expose the Android gateway's port `8080` directly to the public internet or create an unauthenticated quick tunnel to it. That endpoint can send SMS, so an exposed or leaked API key could create unexpected messages and carrier charges.

For remote OTP delivery, keep the phone gateway private and connect only the trusted OTP backend to it over a private VPN or authenticated tunnel. If you put a public HTTPS endpoint in front of a service, add access controls and rate limits at that edge; keep database credentials and the OTP backend key on trusted servers. See [SECURITY.md](SECURITY.md) and [BACKEND_OTP_INTEGRATION.md](BACKEND_OTP_INTEGRATION.md) before deployment.

---

## 🔨 Building from Source

```bash
# Clone this repository
git clone https://github.com/sk-mallick/Free-OTP-Gateway.git
cd Free-OTP-Gateway

# Build release and debug APKs using Gradle
./gradlew assembleRelease assembleDebug
```
The compiled APK will be generated at `app/build/outputs/apk/release/app-release.apk`.

---

## 👤 Author & License

Created and maintained by **Subham Kumar Mallick** ([@sk-mallick](https://github.com/sk-mallick)).

Distributed under the **MIT License**. See [LICENSE](LICENSE) for details.
