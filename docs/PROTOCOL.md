# VirtuaMouse Protocol — complete reference (v1.3)

Phone = Android app (client). PC = Windows app (server). Bluetooth Classic RFCOMM is the pairing
and control channel and carries the input: it is the only link. (Wi-Fi Direct, an optional fast link
of older versions, was removed from the Windows app in 1.0.14 and from the APK in 1.0.20; see
"Wi-Fi Direct (removed)" below.) Both sides MUST match byte-for-byte. This document merges TASK-0, TASK-8, TASK-21 and TASK-23.

---

## Transport

- **Bluetooth Classic RFCOMM**. PC listens (`Winsock AF_BTH / BTHPROTO_RFCOMM`, port `BT_PORT_ANY`)
  and registers an SDP record (`WSASetService`) with service class UUID
  `5f1c9a3e-7d42-4b8e-9c6a-2e3f4d5a6b7c`, service name `VirtuaMouse`.
- Phone connects with
  `BluetoothAdapter.getRemoteDevice(<bt address from QR>).createInsecureRfcommSocketToServiceRecord(UUID)`.
  No OS-level bonding required; all security is at application level. No discovery scan needed
  because the QR carries the address.
- **Frame format**: `u16 big-endian length` (1..=1024) followed by `length` bytes of payload.
  `payload[0]` = frame type.
- All integers **big-endian**. UUIDs = 16 raw bytes in RFC 4122 order.
- Public keys = NIST P-256, SEC1 **uncompressed** (65 bytes, `0x04||X||Y`).
  ECDH output = 32-byte X coordinate.
- `base64url` = RFC 4648 URL-safe alphabet, **no padding**.

---

## Identities (generated once, stored locally)

- PC: `pc_id` (random UUID v4), `pc_name` (default: Windows computer name),
  static P-256 key `S_pc`.
- Phone: `phone_id` (random UUID v4), `phone_name` (default: device name / `Build.MODEL`),
  static P-256 key `S_ph`.

---

## QR code (shown by the PC, generated locally, offline)

Text of the QR:
```
vmouse://pair?v=1&id=<pc_id>&name=<percent-encoded pc_name>&bt=<AA:BB:CC:DD:EE:FF>&pk=<base64url S_pc pub (65 B)>&tk=<base64url token (16 B)>&exp=<unix seconds>
```
- `tk` = 16 random bytes, **single use**, valid 5 minutes. The PC makes a new token+QR after every
  successful pairing, every 5 minutes, and when the user presses "New code".
- No password and no permanent secret is in the QR.
- Bluetooth address uppercase with colons (Android `getRemoteDevice` needs uppercase).
- Phone checks `v == 1` and that all fields parse; it does NOT reject on `exp` (clock skew) —
  the PC enforces expiry.

---

## Handshake (plaintext frames)

### HELLO (phone→PC, type 0x01)
```
[0x01][version=1][mode u8: 0=PAIR, 1=RECONNECT, 2=WIFI_ATTACH (removed: always refused)]
[target_pc_id 16][phone_id 16][E_ph 65][S_ph 65][nonce_ph 16]
[name_len u8][phone_name UTF-8, ≤64 bytes]
```
PC checks, in order, and answers `REJECT` (then closes) on failure:
1. version != 1 → REJECT 6
2. target_pc_id != own pc_id → REJECT 7
3. RECONNECT and (phone_id not authorized or S_ph != stored key) → REJECT 2
4. PAIR and no valid unexpired unused token → REJECT 3
5. another phone already has an active session → REJECT 4
   (exception: if the active session belongs to the SAME phone_id, drop the old session and continue)
6. WIFI_ATTACH (mode 2, only sent by old phone apps) → REJECT 8

### CHALLENGE (PC→phone, type 0x02)
```
[0x02][pc_id 16][E_pc 65][nonce_pc 16]
```

### Key schedule (both sides)
```
th     = SHA-256( HELLO payload (whole payload incl. type byte) || CHALLENGE payload )
dh_ee  = ECDH(e_ph, E_pc)
dh_es  = ECDH(e_ph, S_pc)   phone side  == ECDH(s_pc, E_ph)  PC side
dh_se  = ECDH(s_ph, E_pc)   phone side  == ECDH(e_pc, S_ph)  PC side
psk    = token (16 B) if mode == PAIR or WIFI_ATTACH, else empty
ikm    = dh_ee || dh_es || dh_se || psk
okm    = HKDF-SHA256(salt = th, ikm, info = ASCII "VirtuaMouse v1", L = 128)
k_p2c  = okm[0..32]    k_c2p = okm[32..64]    ck_phone = okm[64..96]    ck_pc = okm[96..128]
```

### AUTH (phone→PC, type 0x03)
`[0x03][HMAC-SHA256(ck_phone, ASCII "phone" || th)]` (32 B). PC compares in constant time;
wrong → REJECT 5.

### RECONNECT: PC sends `ACCEPT` at once.
### PAIR: PC sends `PENDING` `[0x06]`, shows "Phone wants to pair" with phone name and the 6-digit
code, waits up to 60 s. Reject/timeout → REJECT 1. Authorize → store
`{phone_id, phone_name, S_ph, paired_at}`, burn the token (new QR), send ACCEPT.

### Verification code (both screens show it)
`SAS = (u32 big-endian of HMAC-SHA256(ck_pc, ASCII "sas" || th)[0..4]) mod 1_000_000`,
printed with 6 digits (leading zeros).

### ACCEPT (PC→phone, type 0x04)
`[0x04][HMAC-SHA256(ck_pc, ASCII "pc" || th) 32][name_len u8][pc_name UTF-8 ≤64]`.

Phone verifies the tag in constant time (proves the PC owns `S_pc` from the QR/storage);
wrong → close, show "PC identity check failed".
Phone stores `{pc_id, pc_name, bt address, S_pc, paired_at}` after a successful PAIR.

### REJECT (type 0x05)
`[0x05][reason u8]`
| code | reason |
|------|--------|
| 1 | rejected by user / timeout |
| 2 | unknown or revoked phone |
| 3 | pairing code expired or not open |
| 4 | busy (another phone is connected) |
| 5 | authentication failed |
| 6 | unsupported version |
| 7 | wrong PC |
| 8 | Wi-Fi attach refused (the Windows app no longer supports Wi-Fi Direct) |

REJECT is unauthenticated: the phone must NOT delete a stored pairing because of it; it stops
auto-reconnect for that PC and tells the user.

---

## Encrypted session (after ACCEPT)

`DATA` type 0x10: `[0x10][counter u64][AES-256-GCM ciphertext || 16-byte tag]`
- key `k_p2c` for phone→PC, `k_c2p` for PC→phone.
- nonce (12 B) = `00 00 00 00 || counter (u64 BE)`.
- AAD = the single byte `0x10`.
- counter starts at 0 in each direction for each session and increases by 1 per frame; the
  receiver requires exactly the expected value (RFCOMM is ordered and reliable) — any mismatch
  or decryption failure closes the connection.

### Plaintext messages inside DATA (first byte = opcode, unknown opcodes ignored)

| op | name | dir | body | meaning |
|---|---|---|---|---|
| 0x20 | MOVE | phone→PC | dx i16, dy i16 | relative pointer movement in pixels (phone applies sensitivity) |
| 0x21 | BUTTON | phone→PC | button u8 (0 left, 1 right, 2 middle), down u8 (1 down, 0 up) | |
| 0x22 | SCROLL | phone→PC | v i16, h i16 | 120 = one wheel notch; v>0 scrolls up (away from user), h>0 scrolls right |
| 0x23 | ZOOM | phone→PC | delta i16 | 120 = one zoom step; >0 zoom in. PC = Ctrl held + vertical wheel(delta) |
| 0x24 | RELEASE_ALL | phone→PC | — | release every held button |
| 0x25 | TEXT | phone→PC | UTF-8, 1..=512 bytes (rest of the payload) | typed on the PC with Unicode key events; `\r\n`/`\n`/`\r` → Enter (one press per `\r\n`), `\t` → Tab, other control chars (< 0x20, 0x7F) skipped. Empty, >512 bytes or invalid UTF-8 = decode error |
| 0x26 | KEY | phone→PC | mods u8, vk u8 | one key press: mods bits 1 Ctrl, 2 Shift, 4 Alt, 8 Win (higher bits must be 0); vk = Windows virtual-key code, ≠ 0. Arrows, Home/End, PageUp/PageDown, Insert/Delete use the extended flag. Other values = decode error |
| 0x30 | PING | phone→PC | t u64 (phone ms) | phone sends every 1 s while connected |
| 0x31 | PONG | PC→phone | t u64 (echo) | PC answers each PING; phone shows round-trip time |
| 0x32 | BYE | both | reason u8: 0 user disconnected, 1 revoked by PC, 2 removed on phone, 3 PC app closing | then close |
| 0x34 | KEEPALIVE | phone→PC | — | sent every 100 ms while the touchpad screen is visible and nothing else was sent for 100 ms. Keeps the Bluetooth link out of low-power sniff mode (first-movement lag). PC: counts as activity, no reply. |
| 0x40 | WIFI_OFFER | PC→phone | ssid_len u8, ssid, pass_len u8, passphrase, ip [4], port u16, ticket [16] | Removed: no longer sent (the layout stays decodable). |
| 0x41 | WIFI_UNAVAILABLE | PC→phone | len u8, UTF-8 reason | Only answer of the PC to LINK_MODE(1) from an old phone app: keep using Bluetooth. |
| 0x42 | LINK_ACTIVE | PC→phone | link u8 (0 Bluetooth, 1 Wi-Fi Direct) | Removed: no longer sent. |
| 0x43 | LINK_MODE | phone→PC | link u8 (0 Bluetooth, 1 Wi-Fi Direct) | Old phone apps only. The PC does not send it any more; on 1 it answers WIFI_UNAVAILABLE, on 0 it does nothing. |
| 0x50 | QL_CONFIG | PC→phone | revision u32, then 20 × [kind u8 (0 empty, 1 program, 2 keys), label_len u8, label UTF-8 ≤24 bytes, icon_crc u32 (CRC-32/IEEE of the PNG, 0 = no icon)] | |
| 0x51 | QL_ICON | PC→phone | slot u8, icon_crc u32, chunk u8, chunks u8, data (≤900 bytes) | PNG split in order |
| 0x52 | QL_LAUNCH | phone→PC | slot u8, revision u32 | |
| 0x53 | QL_RESULT | PC→phone | slot u8, ok u8, msg_len u8, msg UTF-8 ≤80 bytes | |
| 0x54 | QL_ICON_REQUEST | phone→PC | slot u8 | |
| 0x60 | WINDOW_ACTION | phone→PC | action u8 (1 = minimize the foreground window) | PC runs only this fixed action; no data from the phone is executed. Old PCs ignore it. |

### Quick launch details (opcodes 0x50–0x54)
- The PC sends QL_CONFIG right after every session start and whenever a slot changes
  (revision = increasing counter persisted on the PC).
- The phone requests icons whose crc it has not cached (QL_ICON_REQUEST), the PC answers with
  QL_ICON chunks.
- QL_LAUNCH with a revision different from the current one → PC does NOT run it, answers
  QL_RESULT(ok 0, "Buttons changed on the PC") and resends QL_CONFIG. Empty slot →
  QL_RESULT(ok 0, "Empty button"). Success → QL_RESULT(ok 1, label).
- Key names (exact strings; Keys action = modifiers first, then one main key, pressed in order,
  released in reverse):
  - Modifiers: Ctrl, Shift, Alt, Win.
  - Main keys: A–Z, 0–9, F1–F24, Enter, Esc, Tab, Space, Backspace, Delete, Insert, Home, End,
    PageUp, PageDown, Up, Down, Left, Right, PrintScreen, CapsLock, VolumeUp, VolumeDown,
    VolumeMute, MediaPlayPause, MediaNext, MediaPrev, MediaStop, BrowserBack, BrowserForward.
  - A Keys action may also be a single main key or a single modifier.

### WINDOW_ACTION details (opcode 0x60)
- Body: `action u8` where `1 = minimize the foreground window`.
- PC runs only this fixed action (no data from the phone is executed). Old PCs ignore it.
- PC implementation: `GetForegroundWindow` + `ShowWindow(SW_MINIMIZE)`; ignore the desktop/shell
  window.

---

## Wi-Fi Direct (removed)

Versions up to PC 1.0.13 / APK 1.0.19 could carry input over a Wi-Fi Direct group (WIFI_OFFER,
TCP handshake with mode 2, LINK_ACTIVE). It is gone: the Windows app starts no group, opens no TCP
listener and stores no connection type; the APK 1.0.20 uses Bluetooth only. What stays, so an old
phone app still works over Bluetooth:

- HELLO mode 2 (WIFI_ATTACH) is answered with REJECT 8.
- LINK_MODE(1) from the phone is answered with WIFI_UNAVAILABLE (the phone stays on Bluetooth at
  once); LINK_MODE(0) needs no answer.
- The PC never sends WIFI_OFFER, LINK_ACTIVE or LINK_MODE.

---

## Robustness / latency rules (both sides)

- Write every frame with **ONE write call** (2-byte length + payload in one buffer), then flush.
  Never write the length and payload separately.
- Exactly **one writer thread per connection** (a queue in front of it). Never write from two
  threads at once.
- PC must NOT use `SO_RCVTIMEO` on the Bluetooth socket (Microsoft: after a receive timeout the
  socket state is indeterminate). Wait for data with `select`/`WSAPoll` (or a dedicated blocking
  reader thread + channel) instead.
- Phone: MOVE is sent at once when ≥ 8 ms passed since the last MOVE on Bluetooth (4 ms on USB),
  otherwise accumulated and flushed by an 8 ms timer (max ~125 Hz; ~250 Hz on USB). Any pending MOVE is flushed BEFORE a
  BUTTON/SCROLL/ZOOM frame. BUTTON frames are never dropped or merged.
- Phone uses MotionEvent historical points; sub-pixel remainders are carried over (no truncation
  loss).
- Liveness: PC treats 8 s without any frame as a lost link. Phone treats 8 s without PONG as a
  lost link.
- On a lost link: PC releases all held buttons (and Ctrl) immediately; phone stops sending input,
  forgets held buttons, and reconnects (mode RECONNECT) only to the last active PC: first retry
  immediate, then 0.5, 1, 2, 4, 8, 15 s (15 s from then on), and again when Bluetooth turns on. Input resumes only after a new
  authenticated ACCEPT.
- Only one active mouse session at a time on both sides.

---

## Test vectors file `protocol_vectors.json` (produced by the Rust side, checked by the Android JVM test)

```json
{
  "phone_static_priv": "hex32",
  "phone_eph_priv": "hex32",
  "pc_static_priv": "hex32",
  "pc_eph_priv": "hex32",
  "phone_id": "uuid",
  "pc_id": "uuid",
  "nonce_ph": "hex16",
  "nonce_pc": "hex16",
  "token": "hex16",
  "phone_name": "Test Phone",
  "pc_name": "Test PC",
  "hello_pair": "hex",
  "challenge": "hex",
  "th": "hex",
  "k_p2c": "hex",
  "k_c2p": "hex",
  "ck_phone": "hex",
  "ck_pc": "hex",
  "auth": "hex",
  "accept": "hex",
  "sas": "6 digits",
  "data_p2c": [
    {"counter": 0, "plain": "hex", "frame": "hex"},
    {"counter": 1, "plain": "hex", "frame": "hex"}
  ],
  "data_c2p": [
    {"counter": 0, "plain": "hex", "frame": "hex"}
  ],
  "hello_reconnect": "hex",
  "th_reconnect": "hex",
  "auth_reconnect": "hex",
  "quick_launch": {
    "ql_config": "hex",
    "ql_icon_chunk": "hex",
    "ql_launch": "hex",
    "ql_result": "hex",
    "ql_icon_request": "hex",
    "data_c2p": [{"counter": 1, "plain": "hex", "frame": "hex"}, ...],
    "data_p2c": [{"counter": 4, "plain": "hex", "frame": "hex"}, ...]
  }
}
```
All hex = lowercase, frames/messages hex = the **payload without** the 2-byte length prefix.
Public keys are derived from the private scalars. `challenge` is the same for both modes.
`data_p2c` plaintexts: MOVE(+5,-3) then BUTTON(left, down); `data_c2p`: PONG(t=1234567890).
The `quick_launch` key contains one QL_CONFIG (3 filled slots, revision 7), one QL_ICON chunk,
QL_LAUNCH(5, 7), QL_RESULT(5, 1, "Notepad"), QL_ICON_REQUEST(5), plus their DATA frames at
PAIR-session counters (c2p 1.., p2c 4..). Keep all old keys unchanged.

---

## Constants reference (from `core/src/protocol.rs`)

```rust
SERVICE_UUID = "5f1c9a3e-7d42-4b8e-9c6a-2e3f4d5a6b7c"
VERSION = 1
MAX_FRAME = 1024
HKDF_INFO = b"VirtuaMouse v1"

// Frame types
T_HELLO = 0x01
T_CHALLENGE = 0x02
T_AUTH = 0x03
T_ACCEPT = 0x04
T_REJECT = 0x05
T_PENDING = 0x06
T_DATA = 0x10

// Plaintext opcodes
OP_MOVE = 0x20
OP_BUTTON = 0x21
OP_SCROLL = 0x22
OP_ZOOM = 0x23
OP_RELEASE_ALL = 0x24
OP_TEXT = 0x25
OP_KEY = 0x26
OP_PING = 0x30
OP_PONG = 0x31
OP_BYE = 0x32
OP_KEEPALIVE = 0x34
OP_WIFI_OFFER = 0x40
OP_WIFI_UNAVAILABLE = 0x41
OP_LINK_ACTIVE = 0x42
OP_LINK_MODE = 0x43
OP_QL_CONFIG = 0x50
OP_QL_ICON = 0x51
OP_QL_LAUNCH = 0x52
OP_QL_RESULT = 0x53
OP_QL_ICON_REQUEST = 0x54
OP_WINDOW_ACTION = 0x60

WINDOW_ACTION_MINIMIZE = 1
LINK_BLUETOOTH = 0
LINK_WIFI_DIRECT = 1

TEXT_MAX = 512
KEY_MOD_CTRL = 1
KEY_MOD_SHIFT = 2
KEY_MOD_ALT = 4
KEY_MOD_WIN = 8

QL_SLOTS = 20
QL_LABEL_MAX = 24
QL_MSG_MAX = 80
QL_ICON_CHUNK = 900
QL_KIND_EMPTY = 0
QL_KIND_PROGRAM = 1
QL_KIND_KEYS = 2

CLOSE_SILENT = 0xFF  // for PcHooks::close_request
```

---

## Version history

- **v1.0** (TASK-0): HELLO, CHALLENGE, AUTH, ACCEPT, REJECT, PENDING, DATA encryption,
  MOVE, BUTTON, SCROLL, ZOOM, RELEASE_ALL, PING, PONG, BYE, QR pairing, Bluetooth only.
- **v1.1** (TASK-8): KEEPALIVE, WIFI_OFFER, WIFI_UNAVAILABLE, LINK_ACTIVE, LINK_MODE,
  Wi-Fi Direct support, robustness rules.
- **v1.2** (TASK-21): QL_CONFIG, QL_ICON, QL_LAUNCH, QL_RESULT, QL_ICON_REQUEST,
  Quick launch (20 slots, revision, icons, program/keys actions).
- **v1.3** (TASK-23): WINDOW_ACTION (0x60) — minimize foreground window.
- **v1.4**: TEXT (0x25) and KEY (0x26) — text and key presses from the phone.
- **PC 1.0.14 / APK 1.0.20**: Wi-Fi Direct removed (see above); the wire format does not change.

The protocol version byte in HELLO stays **1** throughout; new opcodes are additive and
ignored by older implementations.
