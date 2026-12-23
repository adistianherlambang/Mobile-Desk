# Mobile Desk

Aplikasi kontrol jarak jauh Android ke Android berbasis WebRTC dengan Cloudflare Workers dan Durable Objects sebagai signaling server tanpa database.

## Struktur Proyek

```text
mobileDesk/
├── PROTOCOL.md          # Kontrak JSON WebSocket signaling dan DataChannel
├── signaling-worker/    # Cloudflare Worker + Durable Objects + token TURN sementara
└── android-app/         # Aplikasi Android Kotlin + Jetpack Compose (Host dan Controller)
```

## Deploy Signaling Worker

```bash
cd signaling-worker
npm install
npx wrangler deploy
```

Untuk mengaktifkan fallback Cloudflare Realtime TURN pada jaringan seluler dengan CGNAT:

```bash
npx wrangler secret put CF_TURN_TOKEN_ID
npx wrangler secret put CF_TURN_API_TOKEN
```

Tanpa kedua secret di atas, Worker tetap berjalan dengan STUN publik Google (`turnEnabled: false`).

## Build dan Install Android

```bash
cd android-app
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Aktifkan **Layanan Aksesibilitas Mobile Desk** di Pengaturan Android pada perangkat yang akan dikontrol (Host) agar tap, swipe, tombol navigasi, keyboard, dan kunci layar berjalan.

## Catatan Platform

- Target minimum: Android 9 (API 28) untuk dukungan penuh `GLOBAL_ACTION_LOCK_SCREEN`.
- Streaming audio sistem (`AudioPlaybackCapture`) otomatis aktif pada Android 10 (API 29) ke atas.
- Hanya koneksi dengan persetujuan manual (Accept/Reject) di perangkat Host yang dapat memulai sesi.
