# WatchLink Task 2 — watchOS app + GitHub Actions build

You are building the WatchLink watchOS app: a Swift/SwiftUI Apple Watch app that
is the BLE peripheral side of WatchLink, our own bridge so an Apple Watch
(already activated with an iPhone) shows notifications from any Android phone.
Notifications first. No call audio in this task.

Working directory: /home/philbert/work/watch-bridge
Read PROTOCOL.md in full first — it is the byte-level contract. The Android app
(com.philbert.watchlink) in android/ already speaks it; your watch app must
match it exactly. All new files go under watch-bridge/watchos/ and
watch-bridge/.github/workflows/. Do not touch anything outside
/home/philbert/work/watch-bridge, and never read or write
/home/ubuntu/.grok, /home/ubuntu/.ssh, /etc/voice-bridge,
/var/www/riley-crm-data, /mnt/dreamos-build, /etc/botopia-drop, or any secrets
file. No sudo. Do not push to git or create any GitHub repo — Philbert handles
the repo and the Actions run in the browser afterwards.

## Deliverable 1 — watchOS app (watchos/)

A modern SwiftUI watchOS app (single app target with @main App, no storyboard).
Deployment target watchOS 10.0. Bundle id com.philbert.watchlink.watchapp.
Dark UI, large tap targets, Digital Crown scrolling.

### BLE peripheral (CoreBluetooth, CBPeripheralManager)

Implement PROTOCOL.md exactly:

- Advertise the WatchLink service UUID
  `8f3a1c10-6b21-4d5e-9c01-77617463686c` with legacy advertising + scan response
  (service data: version 0x01, flags byte with bit 0 = link window open, then
  the 8-byte session id while a window is open, otherwise the 8-byte watch id;
  local name `WatchLink` in the scan response). Restart advertising within one
  second of a disconnect. Never scan or connect out — the phone is the central.
- Characteristics with the exact UUIDs, properties, and directions from
  PROTOCOL.md: Notification `...1c11` (write), Ack `...1c12` (read, notify),
  Command `...1c13` (write, notify), Health `...1c14` (read, notify).
- Frame codec: the 8-byte header (flags, type, uint16 BE sequence, uint16 BE
  total, uint16 BE fragment length) + fragment, chunked reassembly, 5-second
  partial-message timeout, max encoded JSON 4096 bytes, `bad_chunk` ack on
  reassembly failure. One in-flight message per characteristic per direction.
- JSON messages: `ntfy` (notification), `ack` (ok / duplicate / rejected /
  busy / too_large / bad_chunk / unauthorized), link handshake, `hello`,
  `find` (both directions), health records. Unknown keys ignored; unknown `t`
  or `v` gets a `rejected` ack with `bad_version` / `bad_type`.
- Link flow: 10-minute single-use link window holding a fresh P-256 ephemeral
  key pair, an 8-byte session id (CSPRNG), a 4-character Crockford confirmation
  code, and an expiry. Show the QR payload JSON (v, wid, name, sid, pk
  base64url uncompressed point, confirm, exp) as a QR code (CoreImage
  CIQRCodeGenerator) plus the manual code `WL1-<first 4 bytes of sid hex>-<confirm>`
  printed under it. On `link.start`: check window, confirmation code, and sid;
  reply `link.ok` (with sid, wid, name, pk, 6-digit fingerprint) or `link.fail`
  (bad_confirm / expired / consumed / busy). Five failed confirmation checks,
  expiry, or a successful `link.ok` burns the window and the ephemeral private
  key is forgotten.
- Shared secret: ECDH secp256r1, x coordinate as 32-byte unsigned big-endian,
  HKDF-SHA256 (salt = 8-byte session id, info `watchlink-link-v1`, L = 32).
  Fingerprint: HMAC-SHA256(link_key, `watchlink-fp-v1`), first 3 bytes mod
  1,000,000, zero-padded to 6 digits. Store link_key + peer identity in the
  watch keychain (SecItem). Ephemeral private keys discarded after the link.
- Hello on every later connection: verify the phone's HMAC proof
  (`watchlink-hello-phone-v1` || phone nonce || watch id bytes), reply
  `hello.ok` with own nonce, echo of the phone nonce, and proof
  (`watchlink-hello-watch-v1` || watch nonce || phone nonce || watch id
  bytes). Drop the connection on a bad proof. No notification body is
  processed until `hello.ok` has been sent on that connection.
- Find-device: on `find` dir=watch start, vibrate + light the screen for `dur`
  seconds (default 30, 1–60) or until stop; ack on the ack characteristic.
  Watch→phone `find` dir=phone start/stop goes out as a notify on the command
  characteristic when the user taps find-phone.
- Health: read today's steps and heart rate via HealthKit (with permission)
  for the health glance. Notifying health records on the health characteristic
  per PROTOCOL.md is in scope if it fits cleanly; if it does not, leave it as
  a clearly marked TODO and say so in the report.
- Reconnect: after a disconnect, restart advertising within one second. The
  phone reconnects; the watch never initiates.

Known tension to resolve and document (do not silently deviate): PROTOCOL.md
says the command characteristic accepts an unencrypted `link.start` during an
open link window, but every other payload is refused until bonding completes
and all characteristics then require link-layer encryption. A single
characteristic has one permission set in CoreBluetooth. Pick the least-bad
faithful approach (for example a separate link-only characteristic, or
app-level enforcement of the state machine on a writeable command
characteristic while the phone side refuses to send bodies until bonded),
implement it, and document the exact choice and its security consequence in
TASK02-REPORT.md.

Known product risk (PROTOCOL.md open question 1): watchOS limits background
BLE peripherals. Implement foreground advertising plus the documented restart
behavior; do not claim background operation works. State the limitation in the
report and the README.

### UI (Phase 2, from the plan)

- Link screen (first run / unlinked): QR code, WL1- code, six-digit
  fingerprint once linked, link-window countdown.
- Main screen: scrolling notifications list, newest first (app name, title,
  first line of body), connection dot. Tap a notification for the full message
  with Dismiss and Reply. Reply: dictation + canned replies, sent as a
  `sms.reply` command message on the command characteristic
  (`{"t":"sms.reply","v":1,"id":"<notification id>","body":"<text>"}`) —
  document this as a v1.1 extension in a short addendum section at the end of
  PROTOCOL.md; the Android side does not handle it yet and that is expected.
  Dismiss is local-only in v1 (no dismiss sync in the protocol).
- Incoming call: a `call`-category notification opens a full-screen
  Answer/Decline alert. Answer sends `{"t":"call.answer","v":1,"id":"..."}`
  on the command characteristic (document as a v1.1 extension alongside
  sms.reply) and the audio stays on the phone. Decline sends
  `{"t":"call.decline","v":1,"id":"..."}`. Display-only: never open an audio
  path.
- Find-phone button on the main screen.
- Health glance: today's steps + heart rate.

### Xcode project

Create watchos/WatchLink.xcodeproj by hand (project.pbxproj + schemes) so it
builds on a GitHub Actions macOS runner with real Xcode and no paid developer
account. Requirements:

- One watchOS app target, SwiftUI lifecycle, no storyboard, no asset catalog
  dependency beyond a minimal AppIcon placeholder if the project demands one
  (a plain generated icon is fine — do not block on artwork).
- Build settings must allow an unsigned CI build: the workflow passes
  CODE_SIGNING_ALLOWED=NO. Do not add any signing identity, provisioning
  profile, or development-team requirement to the project. No entitlements
  file unless a capability genuinely needs one (HealthKit does not need an
  entitlement for basic read; if you add one, justify it in the report).
- Swift files organized by feature (BLE peripheral, crypto, link, UI).
  Keep the file count reasonable — this is v1, not a framework.

## Deliverable 2 — GitHub Actions workflow (.github/workflows/build-watchos.yml)

A workflow that builds the watch app on a macOS runner with real Xcode:

- `runs-on: macos-26`, `workflow_dispatch` trigger (manual runs only — no
  push trigger, so a stray commit never burns the allowance).
- Steps: check out, select the Xcode that ships on macos-26 (print
  `xcodebuild -version`), then
  `xcodebuild -project watchos/WatchLink.xcodeproj -scheme WatchLink -destination 'generic/platform=watchOS' CODE_SIGNING_ALLOWED=NO build`
  (use `archive` instead of `build` only if `build` cannot produce the .app
  bundle we need as an artifact — say which you chose and why in the report).
- Upload the built `.app` bundle as an artifact named `WatchLink-watchOS`
  (upload-artifact v4). Keep the workflow short and pinned to action major
  versions.
- Validate the YAML yourself (parse it with python3 -c yaml or equivalent)
  and confirm every file the workflow references exists in the tree.

## Deliverable 3 — docs + report

- Update README.md with a watchOS section: what the watch app does, how the
  CI build works, what the artifact is (an unsigned .app — it proves the app
  compiles and links; installing it on a real watch needs signing/sideload,
  which is a later step), and what still needs a real watch + real phone.
- TASK02-REPORT.md in watch-bridge/ listing: files created, the exact
  encryption/link-characteristic decision and its consequence, the
  protocol v1.1 extension messages added, anything stubbed or left as TODO,
  the background-BLE limitation as it stands, and anything you could not
  verify on this VM.
- Append the v1.1 extension messages (sms.reply, call.answer, call.decline)
  to PROTOCOL.md as a clearly marked addendum. Do not rewrite the v1 spec.

## Verification (must do before finishing)

- There is no Xcode on this Linux VM, so you cannot compile the watch app
  here. Do not pretend otherwise. Instead: hand-check the .pbxproj (every
  file reference resolves to a real file, every Swift file is in the target's
  Sources build phase, build settings are consistent), re-read every Swift
  file for API misuse against the watchOS SDK as you understand it, parse the
  workflow YAML, and list the full file tree in the report. The GitHub
  Actions run is the real compile check and Philbert runs it next — your job
  is to make the first run fail for at most a small, obvious reason, not a
  structural one.
- If Swift for Linux is installable quickly, you may use it only to
  syntax-check pure-logic files that do not import WatchKit, CoreBluetooth,
  HealthKit, CryptoKit, or SwiftUI. Do not install a toolchain just to check
  one file — the Actions run is the check.

## Report back

When done, write TASK02-REPORT.md as above. Do not mark the task complete
until the report exists and the workflow YAML parses and references real files.
