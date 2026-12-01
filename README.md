# WatchLink

WatchLink is a small BLE bridge so an Apple Watch that is already activated with an iPhone can show notifications from any Android phone. The phone is the GATT central. The watch app is the peripheral. This repository is the protocol and the Android scaffold. There is no watch app here yet, and there is no call audio.

The byte-level contract is [PROTOCOL.md](PROTOCOL.md).

## What the Android app does

Package `com.philbert.watchlink`. Min SDK 26, target SDK 35.

- A notification listener reads posted notifications (package, title, text, time) and hands them to a `NotificationSender`.
- The BLE central scans for the WatchLink service UUID, connects, discovers services, writes notification JSON, waits for acks, and reconnects with backoff when the link drops.
- The link screen scans the QR code the watch shows, and also accepts the printed `WL1-` code when the camera is unavailable.
- The main screen shows link status and the connected watch name, and can send a test notification through the same sender the listener uses.

Call audio, SMS sending, and Health Connect writes are not implemented. The hooks are empty `TODO` stubs in `android/app/src/main/java/com/philbert/watchlink/stub/FutureStubs.kt`. A `call` notification is still forwarded as a banner. The health characteristic is parsed and then dropped on the floor.

## Barcode library

QR decoding uses ZXing `core` 3.5.3 (`com.google.zxing:core`) plus CameraX 1.3.4.

ZXing core is the maintained decoder. CameraX is the maintained camera pipeline (preview + `ImageAnalysis`) and does not need Google Play services. The unmaintained `zxing-android-embedded` wrapper (journeyapps) is intentionally not a dependency: its last release is years old, and it pulls its own camera stack. CameraX 1.3.4 has no `ImageProxy.toBitmap()`, so the scanner reads the Y plane of the YUV frame and feeds that luminance buffer to ZXing.

If camera permission is denied, type the code printed under the QR (`WL1-XXXXXXXX-YYYY`).

## Build

You need JDK 17 and Android SDK platform 35 (API 34 or newer is the product floor; this project compiles against 35) with build-tools 35.0.0. The Gradle wrapper is 8.9. Android Gradle Plugin is 8.7.3.

```bash
cd android
./gradlew assembleDebug
```

The debug APK is `android/app/build/outputs/apk/debug/app-debug.apk`.

Install on a phone that has `adb` debugging turned on:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` points `sdk.dir` at the SDK on this machine and is gitignored. On another machine, create `android/local.properties` with your own `sdk.dir`, or let Android Studio write it.

### aarch64 hosts

Google's SDK build-tools and the AAPT2 binary that Android Gradle Plugin downloads from Maven are linux/x86_64. On an arm64 machine those binaries do not run. Point Gradle at a native `aapt2` from your user Gradle config, not from the project file, so the project stays portable:

```properties
# ~/.gradle/gradle.properties
org.gradle.java.home=/path/to/jdk-17
android.aapt2FromMavenOverride=/path/to/build-tools/35.0.0/aapt2
```

On this workstation that override is a static aarch64 `aapt2` 2.20 copied over the official build-tools 35.0.0 tree (the jars stay the official ones). `assembleDebug` does not need `adb`.

## Run it

1. Install the APK and open WatchLink.
2. Allow Bluetooth (and, on Android 11 and older, nearby-device location). On Android 13+ allow notifications so the foreground service and the find-phone alert can post.
3. In system settings, grant WatchLink notification access. The main screen links there when access is missing.
4. On the watch, open the link window so it shows a QR code and a `WL1-` code. In the app, choose **Link a watch**, scan the QR, or type the code.
5. Compare the six-digit fingerprint the phone shows with the one on the watch. Bonding is Just Works. The phone will not send notification text until the bond is up and the hello proofs match.
6. **Send test notification** pushes a fake notification through the same path as a real one. **Ring the watch** sends a find-device command once the link is ready.

The connection service stays in the foreground while a watch is linked so the phone can reconnect after the process is backgrounded. The phone is the only side that starts a connection. After a drop it scans again with backoff (1, 2, 4, 8, then 15 seconds).

## The watchOS app

`watchos/` is a Swift/SwiftUI watchOS app (bundle id
`com.philbert.watchlink.watchapp`, deployment target watchOS 10.0). It is the
BLE peripheral side of the protocol: it advertises the WatchLink service,
shows the link `WL1-` code (no QR image in v1 — CoreImage is not available on watchOS), receives notifications, shows a call banner,
rings on find-device, and shows a steps / heart-rate glance. See
TASK02-REPORT.md for what it implements and what it deliberately does not.

### CI build (GitHub Actions)

The watch app builds on a GitHub Actions macOS runner with real Xcode — there
is no Mac here and ipeddle cannot build watchOS targets. The workflow is
`.github/workflows/build-watchos.yml` and is manual-only
(`workflow_dispatch`), so a stray commit never burns the $12/month included
Actions compute allowance (macOS minutes cost 10x Linux).

```text
Actions tab -> Build WatchLink watchOS -> Run workflow
```

The build is unsigned (`CODE_SIGNING_ALLOWED=NO`) and uploads the
`WatchLink.app` bundle as the `WatchLink-watchOS` artifact. The artifact
proves the app compiles and links; installing it on a real watch still needs
signing/sideload (WatchBridge, 7-day refresh on a free account), which is a
later step. No paid developer account is used anywhere in this build.

## What still needs a real watch and a real phone

The watchOS app exists in this tree now, but these checks cannot be completed from a build machine:

- The watch advertising the service UUID and the 10-byte service-data id, then accepting a GATT connection.
- Scanning the live QR, completing ECDH, showing the fingerprint, and finishing BLE bonding.
- A posted phone notification arriving on the watch, including chunked bodies and the ack.
- Find-device in both directions (watch rings the phone, phone rings the watch).
- Reconnect after the watch goes out of range and comes back.
- Camera focus, permission denial, and the manual-code fallback on a physical device.
- Whether the watch keeps advertising while the app is backgrounded (watchOS
  limits background BLE peripherals; see PROTOCOL.md open question 1).

Unit tests cover HKDF, the ECDH link key, frame chunking, notification JSON, body truncation, and QR / manual-code parsing. They do not open Bluetooth or a camera.

## Out of this task

- Call audio. A call notification is display-only.
- Sending SMS or inline replies.
- Writing steps, heart rate, sleep, or workouts into Health Connect. The health message format is specified in PROTOCOL.md only.
