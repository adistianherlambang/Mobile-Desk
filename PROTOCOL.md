# Protokol Mobile Desk

Dokumen ini menjadi kontrak pesan antara `signaling-worker` dan `android-app`.

## 1. Endpoint HTTP

- `GET /health`
  - Response: `{ "ok": true, "service": "mobile-desk-signaling" }`
- `GET /ws?id=<9_digit>&name=<nama_perangkat>`
  - Upgrade ke WebSocket di Durable Object `SignalingHub`.
  - Validasi `id` wajib 9 digit angka.
- `POST /api/ice-servers`
  - Body JSON: `{ "deviceId": "<9_digit>" }`
  - Jika secret `CF_TURN_TOKEN_ID` dan `CF_TURN_API_TOKEN` terpasang, Worker meminta kredensial TURN sementara ke Cloudflare Realtime TURN.
  - Jika belum terpasang, Worker mengembalikan STUN publik Google dengan `turnEnabled: false`.

## 2. Pesan WebSocket Signaling

Semua pesan berupa JSON dengan field `type`.

### Dari Server ke Client

- `{ "type": "registered", "id": "123456789" }`
- `{ "type": "incoming_call", "from": "987654321", "fromName": "SM-G998B" }`
- `{ "type": "call_accepted", "from": "123456789", "fromName": "V2030" }`
- `{ "type": "call_rejected", "from": "123456789", "reason": "declined" | "busy" | "offline" }`
- `{ "type": "offer", "from": "123456789", "sdp": "..." }`
- `{ "type": "answer", "from": "987654321", "sdp": "..." }`
- `{ "type": "ice", "from": "123456789", "candidate": "...", "sdpMid": "...", "sdpMLineIndex": 0 }`
- `{ "type": "hangup", "from": "123456789", "reason": "ended" | "disconnected" }`
- `{ "type": "error", "message": "..." }`

### Dari Client ke Server

- `{ "type": "ping" }` (dibalas `{ "type": "pong" }`)
- `{ "type": "call", "target": "123456789" }`
- `{ "type": "accept", "target": "987654321" }`
- `{ "type": "reject", "target": "987654321", "reason": "declined" | "busy" }`
- `{ "type": "offer", "target": "987654321", "sdp": "..." }`
- `{ "type": "answer", "target": "123456789", "sdp": "..." }`
- `{ "type": "ice", "target": "987654321", "candidate": "...", "sdpMid": "...", "sdpMLineIndex": 0 }`
- `{ "type": "hangup", "target": "123456789" }`

Arah negosiasi WebRTC:
1. Controller mengirim `call` ke Host.
2. Host menampilkan dialog Accept/Reject.
3. Jika Accept, Host mengirim `accept`, meminta izin MediaProjection, lalu mengirim `offer` ke Controller (Host punya track video layar dan audio sistem).
4. Controller membalas `answer`, lalu kedua sisi saling bertukar `ice`.
5. DataChannel `control` dibuat oleh Host saat membuat `offer`.

## 3. Pesan DataChannel `control`

Koordinat `x`, `y`, `x1`, `y1`, `x2`, `y2` dinormalisasi ke rentang `0.0` sampai `1.0` terhadap dimensi layar Host.

- `{ "type": "tap", "x": 0.5, "y": 0.5 }`
- `{ "type": "long_press", "x": 0.5, "y": 0.5, "durationMs": 600 }`
- `{ "type": "swipe", "x1": 0.5, "y1": 0.8, "x2": 0.5, "y2": 0.2, "durationMs": 300 }`
- `{ "type": "nav", "action": "back" | "home" | "recents" | "notifications" | "quick_settings" | "lock" }`
- `{ "type": "text", "text": "halo" }`
- `{ "type": "key", "action": "enter" | "backspace" | "delete" | "select_all" | "clear" | "copy" | "paste" }`
- `{ "type": "volume", "action": "up" | "down" | "mute" }`
- `{ "type": "clipboard_set", "text": "..." }`
- `{ "type": "clipboard_get" }`
- `{ "type": "clipboard_data", "text": "..." }`
- `{ "type": "screen_info", "width": 1080, "height": 2400, "rotation": 0 }`
- `{ "type": "ping", "ts": 1700000000000 }`
- `{ "type": "pong", "ts": 1700000000000 }`
