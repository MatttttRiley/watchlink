# WatchLink Task 1 — BLE protocol + Android app scaffold

You are building WatchLink: our own Xiaomi-Connect-style bridge so an Apple Watch
(already activated with an iPhone) works with any Android phone. Notifications first.
No call audio in this task.

Working directory: /home/philbert/work/watch-bridge
All new files go under that directory. Do not touch anything outside it, and never
read or write /home/ubuntu/.grok, /home/ubuntu/.ssh, /etc/voice-bridge,
/var/www/riley-crm-data, /mnt/dreamos-build, /etc/botopia-drop, or any secrets file.
Install toolchains user-locally under /home/philbert (SDKMAN for Java 17, Android
cmdline tools to /home/philbert/Android/Sdk). No sudo.

## Deliverable 1 — PROTOCOL.md

Design the BLE protocol the watch app and Android app will speak. Include:

- GATT service UUID + characteristic UUIDs (notification write, ack/status,
  command channel for find-device ring, health data channel).
- Which side is central/peripheral (Android = central, watch = peripheral).
- JSON message format for a notification: id, app name, title, body, timestamp,
  category. Ack format. Max size + chunking rule for long bodies.
- Link/pairing flow: watch shows a QR code, Android app scans it; what the QR
  encodes and how the two sides trust each other afterwards (shared secret
  exchanged at link time, BLE bonding).
- Find-device command format (both directions).
- Health sync message format (steps, heart rate, sleep, workout) — spec only,
  implementation is a later phase.
- Reconnect behavior: what happens when BLE drops, who re-initiates.
- Security notes: what is encrypted (BLE bonding) and what is not.

## Deliverable 2 — Android app scaffold (Kotlin, Gradle)

Package: com.philbert.watchlink. Min SDK 26, target SDK 34+.

- NotificationListenerService that captures posted notifications (package, title,
  text, time) and forwards them through a sender interface.
- BLE central: scan for the watch peripheral by service UUID, connect, discover
  services, write notification JSON to the characteristic, handle acks, auto-reconnect.
- Link screen: QR scan (use a maintained barcode library; justify the choice in
  the README) with a manual-code fallback.
- A simple main screen: link status, connected watch name, a "send test
  notification" button that pushes a fake notification through the same path.
- No call audio, no SMS sending, no Health Connect writes in this task — leave
  clear TODO stubs where they will go.

## Verification (must do before finishing)

- Run `./gradlew assembleDebug` in the android/ directory until it succeeds.
  Fix every build error yourself.
- Write a README.md in watch-bridge/ explaining how to build and install the app,
  and what still needs a real watch + real phone to test.

## Report back

When done, append a TASK01-REPORT.md in watch-bridge/ listing: files created,
the build result (exact gradle output tail), the protocol's open questions, and
anything you could not verify on this VM.
