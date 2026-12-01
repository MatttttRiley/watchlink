# WatchLink BLE protocol

Version 1. Watch app and Android app speak this protocol. Notifications are the
first feature. Call audio is out of scope: a notification whose category is
`call` is display-only and must not open an audio path.

The watch in this product is an Apple Watch that stays activated against an
iPhone. WatchLink is an extra BLE session run by our watch app. It does not
replace Apple's system pairing.

## Roles

| Side | BLE role | Who starts a connection |
| --- | --- | --- |
| Android phone | GATT **central** | Always. The phone scans and calls connect. |
| Watch app | GATT **peripheral** | Never. The watch advertises and accepts. |

The phone holds `NotificationListenerService` and pushes notifications out.
Centrals are the side that initiate GAP connections, so the phone reconnects
after a drop. The watch restarts advertising within one second of a disconnect
and does not scan for the phone.

## UUIDs

All custom UUIDs share one base. The first group identifies the attribute.
The last six bytes are ASCII `watchl` (`77 61 74 63 68 6c`).

| Attribute | UUID | Properties | Direction |
| --- | --- | --- | --- |
| WatchLink service | `8f3a1c10-6b21-4d5e-9c01-77617463686c` | — | Advertised |
| Notification | `8f3a1c11-6b21-4d5e-9c01-77617463686c` | Write, Write Without Response | Phone → watch |
| Ack / status | `8f3a1c12-6b21-4d5e-9c01-77617463686c` | Read, Notify | Watch → phone |
| Command | `8f3a1c13-6b21-4d5e-9c01-77617463686c` | Write, Write Without Response, Notify | Both |
| Health | `8f3a1c14-6b21-4d5e-9c01-77617463686c` | Read, Notify | Watch → phone |
| Client Characteristic Configuration | `00002902-0000-1000-8000-00805f9b34fb` | — | Standard CCCD |

The phone writes notifications with **Write With Response** only. Write Without
Response is advertised so a later revision can use it, and v1 phones must not.

The phone enables notifications (CCCD value `0x0001`, little-endian) on ack,
command, and health after service discovery. It does not enable indications.

### GATT permissions across the link window

During an open link window the command characteristic accepts an unencrypted
`link.start` write. Every other payload is refused until bonding completes.

After the watch has stored a link, all four characteristics require link-layer
encryption (`READ/WRITE_ENCRYPTED`). The watch rejects plaintext notification
bodies. The phone refuses to write a notification body unless
`BluetoothDevice.BOND_BONDED` is set for the current connection.

## Advertising

Legacy advertising (31-byte ADV) plus a scan response. The 128-bit service UUID
alone is 18 bytes, so the id used for matching lives in service data, and the
UUID is repeated in the scan response so Android's `ScanFilter` can see it.

Advertising PDU:

| AD structure | Length | Value |
| --- | --- | --- |
| Flags | 3 | LE General Discoverable, BR/EDR not supported |
| Service Data, 128-bit UUID | 2 + 16 + 10 | WatchLink service UUID, then 10 payload bytes |

Service data payload:

| Offset | Size | Meaning |
| --- | --- | --- |
| 0 | 1 | Version = `0x01` |
| 1 | 1 | Flags. Bit 0 = link window open. Bits 1–7 reserved, set to 0. |
| 2 | 8 | If bit 0 is set, the link session id. Otherwise the watch id. |

Scan response:

| AD structure | Value |
| --- | --- |
| Complete list of 128-bit Service UUIDs | WatchLink service |
| Complete local name | `WatchLink` when it fits |

Connectable undirected advertising. Interval while a phone is linked and not
connected: 100 ms to 500 ms. Interval while idle and unlinked: 1 s to 2 s.
The exact interval is an open question (battery versus how fast the phone
finds the watch).

The phone never treats the MAC address as the identity. The watch uses a
resolvable private address. After bonding, Android may resolve it with the
IRK, but the phone still matches the 8-byte id in service data.

## Framing

ATT payload for one write is `writeCap = negotiated ATT_MTU - 3`. The phone
requests MTU 247 (244-byte payload). The default MTU is 23 (20-byte payload).
Both sides use the MTU from the exchange, not a guessed value.

Every write and every notification payload is one frame:

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 1 | Flags |
| 1 | 1 | Type |
| 2 | 2 | Sequence, uint16 big-endian |
| 4 | 2 | Total frames in this message, uint16 big-endian |
| 6 | 2 | Length of this frame's fragment, uint16 big-endian |
| 8 | N | Fragment. N must equal the length field and `8 + N` must equal the ATT payload size. |

Flags:

| Bit | Meaning |
| --- | --- |
| 0 | Message is chunked (total > 1). Clear when the whole message fits in one frame. |
| 1 | More frames follow. Clear on the last frame. |
| 2 | Fragment bytes are UTF-8 JSON. Set for every v1 message. |
| 3–7 | Reserved. Send 0. Receivers ignore them. |

Types:

| Code | Name | Used on |
| --- | --- | --- |
| 1 | Notification | Notification characteristic |
| 2 | Ack | Ack characteristic, and command characteristic when the phone acks |
| 3 | Command | Command characteristic |
| 4 | Health | Health characteristic |
| 5 | Link | Command characteristic (`link.*`, `hello.*`, `unlink`) |

A single-frame message uses sequence 0, total 1, bit 0 clear, bit 1 clear.

Chunking:

- Fragment size is `writeCap - 8`. If `writeCap < 16`, the sender aborts the message. That only happens below the BLE minimum MTU.
- Sequence starts at 0 and increases by 1 with no gaps.
- One in-flight message per characteristic per direction. A new sequence 0 replaces a partial buffer.
- The receiver drops a partial message after 5 seconds.
- Out-of-order sequence, a mismatched total, or a length that does not match the fragment is a protocol error. The watch acks `bad_chunk` and drops the buffer. The phone does not retry a `bad_chunk`; it sends the whole message once more, then reports failure.
- Maximum encoded JSON is **4096 bytes**. Larger messages are not sent. The phone surfaces `too_large` locally.
- Reliability of each chunk is ATT Write With Response. The application ack covers the whole message, not each chunk.
- If the link drops mid-message, the sender discards the partial send and retries the full message after the next successful `hello.ok`, if the notification is still worth delivering.

Worked example. MTU 23, `writeCap` 20, fragment 12. A 100-byte JSON notification is 9 frames (8 × 12, then 4). MTU 247, fragment 236. A 4096-byte message is 18 frames.

## JSON

UTF-8. Object keys are short. Unknown keys are ignored. Unknown `t` or `v` on a request produces an ack with `status` `rejected` and `err` `bad_version` or `bad_type`. Senders set `v` to `1`.

### Notification (phone → watch)

```json
{
  "t": "ntfy",
  "v": 1,
  "id": "8f3a1c10e5",
  "app": "com.example.chat",
  "name": "Messages",
  "title": "Ada",
  "body": "On my way",
  "ts": 1732660000000,
  "cat": "msg"
}
```

| Field | Type | Rule |
| --- | --- | --- |
| `id` | string | 1–64 ASCII characters, unique per posted notification. Stable if the same status bar item is reposted. |
| `app` | string | Android package name, max 128 characters. |
| `name` | string | Launcher label, max 64 Unicode scalars. The package name is the fallback. |
| `title` | string | Max 128 Unicode scalars. |
| `body` | string | Max **2048 UTF-8 bytes**. The phone truncates on a code-point boundary and appends `…` if it had to cut. |
| `ts` | number | Unix epoch milliseconds when the phone observed the notification. |
| `cat` | string | One of `msg`, `email`, `call`, `social`, `reminder`, `other`. |

`call` means "show a call banner". It is not permission to start audio, SCO, HFP, or a microphone. This phase does not do those.

The phone skips its own package and group-summary notifications so a test notification and the ongoing connection notice do not loop.

### Ack

Watch → phone on the ack characteristic, as a notification. Phone → watch acks (only for commands the watch notified) are written to the command characteristic. Same object either way.

```json
{
  "t": "ack",
  "v": 1,
  "id": "8f3a1c10e5",
  "seq": 0,
  "status": "ok",
  "err": null
}
```

| `status` | Meaning |
| --- | --- |
| `ok` | Message accepted (reassembled, if chunked). |
| `duplicate` | `id` was already accepted. Phone treats this as success. |
| `cont` | Optional. Chunk `seq` was stored. Not required, because ATT write-with-response already covers each chunk. |
| `rejected` | Malformed, bad version, or wrong state. |
| `busy` | One message is already in flight. Phone retries the whole message once after 1 second. |
| `too_large` | Encoded JSON over 4096 bytes, or body over the cap. Phone must not send these. |
| `bad_chunk` | Reassembly failed. |
| `unauthorized` | No bond, or `hello` did not succeed. Phone must not retry bodies until the next `hello.ok`. |

`seq` is the sequence the ack refers to. For a completed message it is the last sequence, or `0` when the message was a single frame. `err` is a short token or JSON `null`.

The phone waits **5 seconds** after the last chunk for `ok` or `duplicate`. On timeout it retries the full message once, then drops it and keeps the queue moving.

## Link and trust

Linking is an out-of-band step plus an in-band handshake, then BLE bonding.

The watch opens a link window for **10 minutes**. The window holds:

- a fresh P-256 (secp256r1) ephemeral key pair
- an 8-byte session id from a CSPRNG
- a 4-character confirmation code drawn uniformly from the Crockford base32 alphabet `0123456789ABCDEFGHJKMNPQRSTVWXYZ`
- an expiry timestamp

The window is single-use. Five failed confirmation checks, expiry, or a successful `link.ok` burns it. The watch forgets the ephemeral private key when the window burns.

### QR payload

UTF-8 JSON, no whitespace required. The phone also accepts the same fields as a `watchlink://link` URI query.

```json
{
  "v": 1,
  "wid": "0123456789ABCDEF",
  "name": "Ada Watch",
  "sid": "A1B2C3D4E5F60718",
  "pk": "BASE64URL",
  "confirm": "7K4P",
  "exp": 1764432000
}
```

| Field | Rule |
| --- | --- |
| `wid` | 16 hex characters. Watch id, 8 bytes. |
| `name` | Display name, 1–32 Unicode scalars. |
| `sid` | 16 hex characters. Session id, 8 bytes. |
| `pk` | Base64url, no padding, of the uncompressed P-256 point: `04 ‖ X ‖ Y`, 65 bytes. |
| `confirm` | 4 Crockford characters. The phone maps `I`/`L`→`1`, `O`→`0`, `U`→`V`, then checks the alphabet. |
| `exp` | Unix seconds. The phone rejects the QR at `exp + 120` to allow a little clock skew. |

URI form:

```text
watchlink://link?v=1&wid=0123456789ABCDEF&name=Ada%20Watch&sid=A1B2C3D4E5F60718&pk=BASE64URL&confirm=7K4P&exp=1764432000
```

### Manual code

Shown under the QR. It does not carry the public key.

```text
WL1-A1B2C3D4-7K4P
```

`WL1-` is the version tag. The next 8 hex characters are the **first 4 bytes** of the session id. The last field is the confirmation code. The phone scans for a link-window advertisement whose session id starts with that prefix, connects, and learns the watch public key from `link.ok`.

### Handshake

1. The phone generates its own P-256 ephemeral key pair.
2. The phone connects to the peripheral whose service data matches `sid` (or the manual prefix) and whose link-window bit is set.
3. The phone writes a link frame to the command characteristic:

```json
{
  "t": "link.start",
  "v": 1,
  "pk": "BASE64URL_PHONE_PUBLIC",
  "confirm": "7K4P",
  "phone": "Pixel 8",
  "sid": "A1B2C3D4"
}
```

`sid` is the full id when the phone scanned a QR, or the 8-hex prefix for a manual code. `phone` is a display name, max 32 scalars.

4. The watch checks the window, the confirmation code, and that `sid` matches. On success it notifies:

```json
{
  "t": "link.ok",
  "v": 1,
  "sid": "A1B2C3D4E5F60718",
  "wid": "0123456789ABCDEF",
  "name": "Ada Watch",
  "pk": "BASE64URL_WATCH_PUBLIC",
  "fp": "048213"
}
```

On failure:

```json
{"t": "link.fail", "v": 1, "err": "bad_confirm"}
```

`err` is `bad_confirm`, `expired`, `consumed`, or `busy`.

5. Both sides compute the same link key. `link.ok` repeats `pk` so a manual-code phone can finish, and so a QR phone can check the key matches the QR.

### Shared secret

ECDH on secp256r1. The input keying material is the x coordinate of the shared secret as a **32-byte unsigned big-endian integer**. If a platform API strips a leading `0x00` or adds a sign byte, pad or trim to 32 bytes before HKDF. Both sides must do this. Raw `generateSecret()` output is not compared across platforms without that step.

HKDF-SHA256, RFC 5869:

| Parameter | Value |
| --- | --- |
| IKM | 32-byte shared secret |
| salt | 8-byte session id |
| info | UTF-8 `watchlink-link-v1` |
| L | 32 |

`link_key` is the 32-byte OKM. Ephemeral private keys are discarded after this. Both sides store `link_key`, the peer long-term identity (watch id or phone name), and the peer ephemeral public key from this session (it identifies the session; it is not reused).

### Fingerprint

Displayed on both screens so a person can see they linked the pair they think they linked.

```text
mac = HMAC-SHA256(link_key, utf8("watchlink-fp-v1"))
n   = (mac[0] << 16) | (mac[1] << 8) | mac[2]
fp  = zero-padded 6 decimal digits of (n mod 1000000)
```

The watch puts `fp` in `link.ok`. The phone computes it independently and aborts if they differ. v1 does **not** wait for a tap on the watch after the code is shown. Whether it should is an open question.

### BLE bonding

After `link.ok` checks out, the phone starts LE bonding (`createBond` on the LE transport). v1 uses Just Works at the SMP layer. There is no system passkey dialog the user must copy. MITM resistance of the first exchange comes from the QR / confirmation code and the short single-use window, not from SMP numeric comparison.

The phone does not send notification bodies until the bond state is `BOND_BONDED`.

Android's public API does not give a normal app a supported way to feed this QR in as SMP out-of-band data. The app-level ECDH above is the supported approach. A later revision can move to numeric comparison if both stacks allow it.

### Hello on every later connection

After the ATT layer is encrypted the phone writes:

```json
{
  "t": "hello",
  "v": 1,
  "nonce": "BASE64URL_16",
  "proof": "BASE64URL_32"
}
```

```text
nonce_p = 16 CSPRNG bytes
proof   = HMAC-SHA256(link_key, utf8("watchlink-hello-phone-v1") || nonce_p || watch_id_bytes)
```

`watch_id_bytes` is the 8 raw id bytes, not the hex text.

The watch checks the proof and notifies:

```json
{
  "t": "hello.ok",
  "v": 1,
  "nonce": "BASE64URL_16",
  "echo": "BASE64URL_PHONE_NONCE",
  "proof": "BASE64URL_32"
}
```

```text
proof = HMAC-SHA256(
  link_key,
  utf8("watchlink-hello-watch-v1") || nonce_w || nonce_p || watch_id_bytes
)
```

`echo` must equal the phone nonce. The phone drops the connection on a bad proof. Three failed hellos in a row stop automatic retries until the user asks to retry or links again. The stored link key is not deleted by a failed hello; the user may be looking at a watch that was reset, and unlink is explicit.

### Unlink

The phone best-effort writes `{"t":"unlink","v":1}` on the command characteristic, removes the BLE bond, deletes `link_key`, and disconnects. The watch deletes `link_key` and the peer identity when it sees `unlink` or when the user unlinks locally. Either side can unlink alone. The other side learns on the next `hello` failure.

## Find device

Both directions use the command characteristic. `id` is a UUID string, max 64 characters. `dur` is seconds, 1 through 60, default 30.

Phone → watch (write):

```json
{"t":"find","v":1,"dir":"watch","act":"start","dur":30,"id":"2b1c"}
{"t":"find","v":1,"dir":"watch","act":"stop","id":"2b1c"}
```

The watch vibrates and lights the screen until `dur` elapses or `stop` arrives. It acks on the ack characteristic with the same `id`.

Watch → phone (notify):

```json
{"t":"find","v":1,"dir":"phone","act":"start","dur":30,"id":"9c02"}
{"t":"find","v":1,"dir":"phone","act":"stop","id":"9c02"}
```

The phone plays the default ringtone and vibrates for `dur` seconds, and posts a high-priority local notification. It writes an ack onto the command characteristic. This is a local alarm. It is not a phone call and it does not capture audio.

## Health sync

Spec only. The Android app in this phase does not write Health Connect, does not request health permissions, and does not interpret these beyond recognizing `t`.

The watch notifies one JSON object per record on the health characteristic, framed like any other message. The phone may later request a catch-up by writing this to the command characteristic:

```json
{
  "t": "health.sync",
  "v": 1,
  "since": 1732500000000,
  "kinds": ["steps", "hr", "sleep", "workout"]
}
```

`since` is Unix milliseconds. The watch replies with records whose interval ends at or after `since`, oldest first, one in flight at a time.

Steps:

```json
{"t":"health","v":1,"kind":"steps","ts":1732660000000,"end":1732663600000,"steps":8421}
```

Heart rate. `bpm` is the sample. `resting` is optional.

```json
{"t":"health","v":1,"kind":"hr","ts":1732660000000,"bpm":72,"resting":58}
```

Sleep. `stage` is `awake`, `light`, `deep`, or `rem`.

```json
{
  "t": "health",
  "v": 1,
  "kind": "sleep",
  "ts": 1732586400000,
  "end": 1732615200000,
  "stages": [
    {"stage": "awake", "start": 1732586400000, "end": 1732587000000},
    {"stage": "light", "start": 1732587000000, "end": 1732594200000},
    {"stage": "deep", "start": 1732594200000, "end": 1732597800000},
    {"stage": "rem", "start": 1732597800000, "end": 1732605000000}
  ]
}
```

Workout. `activity` is a short token (`run`, `walk`, `cycle`, `other`). Distances are meters.

```json
{
  "t": "health",
  "v": 1,
  "kind": "workout",
  "ts": 1732660000000,
  "end": 1732663600000,
  "activity": "run",
  "kcal": 320,
  "distance_m": 5200,
  "avg_hr": 148
}
```

The phone acks a health record on the command characteristic with the usual ack object. `id` for a health ack is `kind` plus `ts` as decimal (`steps:1732660000000`) unless a future revision adds an explicit `id`.

## Reconnect

1. The watch, while not in a connection, advertises as above. After a disconnect it starts advertising again within one second. It does not connect out.
2. The phone is the only side that reconnects.
3. On `STATE_DISCONNECTED`, a GATT error (including Android status 133), or Bluetooth toggling off and on, the phone closes the GATT client and tries again.
4. Backoff is 1 s, 2 s, 4 s, 8 s, then 15 s, with ±20% jitter. A successful `hello.ok` resets the backoff.
5. Each attempt scans for the WatchLink service UUID and matches service data to the stored watch id. The phone may try `connectGatt` on the last address first, but a miss falls back to the scan. A resolvable private address goes stale.
6. Bluetooth off: stop scanning, show disconnected. Bluetooth on: scan immediately.
7. Notifications that arrive while the link is down sit in a queue of at most 32. The oldest is dropped past that. The queue flushes, in order, only after `hello.ok`.
8. A failed bond prompt is not retried in a tight loop. The phone waits the normal backoff and tries bonding again on the next connection. The user can also tap retry.
9. Unlink stops reconnects until the next successful link.

## Security

| Data | Protection in v1 |
| --- | --- |
| QR payload and manual code | Not encrypted. Anyone who can see the watch screen during the window can attempt to link. The window is 10 minutes, single-use, and burned after five bad codes. |
| `link.start` / `link.ok` before bonding | Not encrypted by BLE. Public keys are public. The confirmation code travels in the write, so a sniffer who is already in range learns it. Linking in private is the mitigation. |
| GATT traffic after `BOND_BONDED` | Encrypted and integrity-protected by LE Secure Connections (AES-CCM) at the link layer. |
| Notification, command, health, ack JSON | No second application-layer cipher in v1. They rely on the bond. The phone must not send them before the bond exists. `hello` proves the peer holds `link_key`. |
| `link_key` at rest on the phone | Android Keystore via encrypted preferences. The watch stores it in its platform keystore. |
| SMP MITM | Just Works bonding does not authenticate the peer. The QR, the confirmation code, and the displayed fingerprint are the MITM story. A racer who reads the QR and connects first can bond. Single-use session id makes the window one winner. |

Not encrypted, on purpose: the advertisement (watch id or session id is visible to scanners), the fingerprint (it is a check value, not a secret), and device display names.

Out of this phase, and not protected because they are not implemented: call audio, SMS send, Health Connect writes.

## Open questions

1. watchOS limits background BLE peripherals. A third-party watch app may have to stay in the foreground, or use a workout / complication session, to keep advertising. That is a product risk for "the watch just works in a pocket".
2. Should `link.ok` wait for a tap on the watch that confirms the fingerprint, instead of accepting as soon as the confirmation code matches?
3. Should notification JSON be AEAD-wrapped with `link_key` so a Just Works bond race does not expose message text to a sniffer who bonded?
4. Dismiss and update sync (the phone telling the watch that a notification was cleared) is not in v1.
5. Advertising interval versus watch battery is unset inside the ranges above.
6. Is one linked phone per watch a hard product rule? v1 assumes yes. A second `link.start` replaces the stored peer.
7. Health records do not yet have a stable `id` separate from `kind` + `ts`. Two samples in the same millisecond would collide.
8. The phone queues 32 notifications across a disconnect. Whether the watch wants a coalesced "you missed N" record instead is undecided.

## Addendum — v1.1 extension messages (Dec 1, 2026)

The v1 spec above is unchanged. These messages are sent by the watch app on
the command characteristic (as framed notifies, type 3) after `hello.ok`.
The Android app does not handle them yet; that is a later task. `id` is the
notification id from the original `ntfy` message.

Reply from the watch (dictation or a canned reply). The phone sends it as a
plain SMS in the same thread; it cannot send true RCS.

```json
{"t": "sms.reply", "v": 1, "id": "8f3a1c10e5", "body": "On my way"}
```

Answer / decline for a `call`-category notification. Answer tells the phone
to pick up; audio stays on the phone. Display-only on the watch: neither
message opens an audio path.

```json
{"t": "call.answer", "v": 1, "id": "8f3a1c10e5"}
{"t": "call.decline", "v": 1, "id": "8f3a1c10e5"}
```

## Addendum — command characteristic encryption (Dec 1, 2026)

v1 says the command characteristic accepts an unencrypted `link.start`
during an open link window, and every other payload is refused until bonding
completes. A single CoreBluetooth characteristic has one permission set, so
the watch app implements it as: the command characteristic is writeable
without encryption, and the watch enforces the state machine in app code —
before `hello.ok` it processes only `link.start` (and `link.fail` replies);
`ntfy` bodies, `find`, and `health.sync` are refused with an `unauthorized`
ack until `hello` succeeds. Notification bodies are additionally protected by
the notification characteristic, which requires link-layer encryption. The
command channel itself relies on the `hello` proof for authentication, not
on a guaranteed encrypted link, until the phone bonds. See TASK02-REPORT.md.
