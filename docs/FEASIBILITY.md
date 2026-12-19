# VirtuaMouse: Bluetooth feasibility notes

Goal: use an Android phone as a mouse for a Windows 11 PC, offline, with low latency and no
extra hardware.

## BLE vs Bluetooth Classic

| | BLE (GATT) | Classic (RFCOMM / SPP) |
|---|---|---|
| Windows 11 role | The PC must be the GATT **server** (peripheral). Windows supports it through WinRT `GattServiceProvider`, but it depends on the adapter's peripheral-role support, which varies by chip and driver. | Server socket + SDP record through plain Winsock (`AF_BTH`). Works on every Bluetooth adapter. |
| Android role | Central: scan, connect, write characteristic (MTU negotiation, queued writes). | `createRfcommSocketToServiceRecordInsecure/Secure(uuid)`: one call, a plain byte stream. |
| Latency | Set by the connection interval, 7.5-15 ms in practice, so about 60-130 updates/s. Phones sometimes pick longer intervals when the screen or app state changes. | About 5-20 ms. Data goes out immediately, no interval scheduling. |
| Power | Lower at idle. | Higher at idle, but the link is only held while the app is in use. |
| Complexity | Scanning, advertising, MTU, characteristic handling, reconnect logic. | A stream: our own framing and AES-GCM records on top. |

This PC's adapter reports Classic, LE, peripheral and central roles all supported,
so both paths would work here. That is not guaranteed on other PCs.

## Why RFCOMM

- Universal on Windows: no dependency on peripheral-role support.
- Lower and steadier latency than BLE, which matters for a mouse.
- A stream is the simplest transport for our own encrypted framing (`protocol` in `vm-core`).
- The phone connects straight to a known address and channel from the QR code and SDP UUID, with no scanning.

BLE stays an option for a later version if battery life matters more than latency.

## Latency and battery measures

- Phone sends at most 125 motion packets/s (8 ms), merging deltas in between.
- Send only on change: no motion, no packets.
- 1 s heartbeat (PING/PONG). The PC drops a silent link after 8 s and releases held buttons.
- No scanning: the QR code carries the PC's Bluetooth address, so the phone connects directly.
- Small frames (a few bytes + 16-byte GCM tag), one `send` per packet, no buffering delay.
- PC side reads with a 250 ms timeout and injects with `SendInput` as soon as a frame arrives.

## Security model

- **Pairing:** the PC shows a QR code with its public key, address and a single-use 16-byte token
  (valid 5 minutes, burned after a successful pairing). The token is mixed into the key schedule,
  so only someone who saw the QR can start a pairing.
- **Keys:** P-256 ECDH (ephemeral and static keys on both sides), HKDF-SHA256 for the session keys,
  AES-256-GCM for every record, counters as nonces (replay and reorder are rejected).
- **Human check:** both screens show the same 6-digit code derived from the handshake; the user
  clicks Authorize on the PC. This blocks a man-in-the-middle who could read the QR.
- **Reconnect:** a known phone proves possession of its static key. No prompt, no token.
- **Revoke:** removing a phone in the app deletes its key and closes the link (BYE 1).
- **At rest:** the PC stores its key protected with Windows DPAPI (current user only); the phone
  uses the Android Keystore. Nothing secret is sent in clear text.
- **One phone at a time:** a second phone gets "busy". Mouse input is only injected after a
  successful encrypted session.

## Offline operation

Everything works without internet, Wi-Fi or an account: the QR code, pairing and the session all
use only the local Bluetooth radio. Settings live in `%APPDATA%\VirtuaMouse\config.json`.

## Still to test with a real phone

- RFCOMM connect by UUID through SDP from Android (channel lookup, `Secure` vs `Insecure` socket
  and the system pairing prompt that Windows may show on the first connection).
- Real end-to-end latency and jitter (phone touch to cursor), and stability over minutes.
- Reconnect after Bluetooth off/on, phone sleep, PC sleep/resume and out-of-range.
- Behavior with several Bluetooth adapters and when other apps hold an RFCOMM channel.
- Battery drain on the phone during a long session.
- Scroll/zoom feel and the 125 Hz cap on slow phones.

## Downloading the Android app from the PC (no internet)

Before installation the phone has no app able to receive a file over Bluetooth from a QR code, so
this one-off step uses a temporary local HTTP server on the PC: random port, random token in the
address, and the server stops when the panel closes or after 15 minutes. Two ways:

- (a) Same Wi-Fi network, internet or not: the panel shows a QR code with the PC's LAN address.
- (b) Temporary Wi-Fi network created by the PC (Wi-Fi Direct in "legacy" mode, random name and
  password): a first QR code joins the network, a second one downloads the APK.

The mouse itself keeps using Bluetooth only.

Limits: the Windows firewall may ask for permission on first start; some phones with mobile data
active try to use them on a network without internet (solution: switch mobile data off for a
moment).
