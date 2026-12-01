# Task 1 report

WatchLink protocol and Android scaffold are in this tree. `./gradlew assembleDebug testDebugUnitTest` succeeded. The debug APK is `android/app/build/outputs/apk/debug/app-debug.apk` (12,725,198 bytes). Nothing was installed on a phone. This VM has no watch, no phone, and no emulator.

## Files created

Already in the tree before this work: `brief-01.md`, `task01.log`.

Project files:

- `PROTOCOL.md`
- `README.md`
- `TASK01-REPORT.md`
- `android/settings.gradle.kts`
- `android/build.gradle.kts`
- `android/gradle.properties`
- `android/.gitignore`
- `android/local.properties` (gitignored; `sdk.dir` for this machine only)
- `android/gradlew`, `android/gradlew.bat`
- `android/gradle/wrapper/gradle-wrapper.properties`
- `android/gradle/wrapper/gradle-wrapper.jar`
- `android/app/build.gradle.kts`
- `android/app/proguard-rules.pro`
- `android/app/src/main/AndroidManifest.xml`
- `android/app/src/main/res/values/strings.xml`
- `android/app/src/main/res/values/colors.xml`
- `android/app/src/main/res/values/themes.xml`
- `android/app/src/main/res/drawable/ic_launcher_foreground.xml`
- `android/app/src/main/res/drawable/ic_stat_watch.xml`
- `android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`
- `android/app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml`
- `android/app/src/main/java/com/philbert/watchlink/WatchLinkApp.kt`
- `android/app/src/main/java/com/philbert/watchlink/BridgeRuntime.kt`
- `android/app/src/main/java/com/philbert/watchlink/MainActivity.kt`
- `android/app/src/main/java/com/philbert/watchlink/LinkActivity.kt`
- `android/app/src/main/java/com/philbert/watchlink/protocol/WatchLinkProtocol.kt`
- `android/app/src/main/java/com/philbert/watchlink/protocol/MiniJson.kt`
- `android/app/src/main/java/com/philbert/watchlink/protocol/FrameCodec.kt`
- `android/app/src/main/java/com/philbert/watchlink/protocol/CryptoBox.kt`
- `android/app/src/main/java/com/philbert/watchlink/protocol/LinkPayload.kt`
- `android/app/src/main/java/com/philbert/watchlink/protocol/Messages.kt`
- `android/app/src/main/java/com/philbert/watchlink/stub/FutureStubs.kt`
- `android/app/src/main/java/com/philbert/watchlink/notify/NotificationSender.kt`
- `android/app/src/main/java/com/philbert/watchlink/notify/NotificationExtractor.kt`
- `android/app/src/main/java/com/philbert/watchlink/notify/WatchNotificationListenerService.kt`
- `android/app/src/main/java/com/philbert/watchlink/notify/NotificationAccess.kt`
- `android/app/src/main/java/com/philbert/watchlink/link/LinkStore.kt`
- `android/app/src/main/java/com/philbert/watchlink/ble/PhoneRinger.kt`
- `android/app/src/main/java/com/philbert/watchlink/ble/WatchNotifications.kt`
- `android/app/src/main/java/com/philbert/watchlink/ble/WatchLinkConnectionService.kt`
- `android/app/src/main/java/com/philbert/watchlink/ble/WatchBleCentral.kt`
- `android/app/src/main/java/com/philbert/watchlink/ui/Theme.kt`
- `android/app/src/main/java/com/philbert/watchlink/ui/MainScreen.kt`
- `android/app/src/main/java/com/philbert/watchlink/ui/LinkScreen.kt`
- `android/app/src/main/java/com/philbert/watchlink/ui/QrScanner.kt`
- `android/app/src/test/java/com/philbert/watchlink/protocol/ProtocolTest.kt`

Toolchain used to build, outside the repo: Temurin 17.0.20.1+1 via SDKMAN at `/home/philbert/.sdkman`, Android cmdline-tools and platform 35 at `/home/philbert/Android/Sdk`. This host is aarch64. Official build-tools ELF binaries are x86_64, so `aapt`, `aapt2`, `aidl`, `dexdump`, `split-select`, and `zipalign` in `build-tools/35.0.0` are static aarch64 replacements. The jars stay the official ones. User-level `~/.gradle/gradle.properties` sets `org.gradle.java.home` and `android.aapt2FromMavenOverride`. Those paths are not in the project `gradle.properties`.

## Build result

Command, from `android/`:

```text
./gradlew assembleDebug testDebugUnitTest --no-daemon --console=plain
```

The first compile failed because CameraX 1.3.4 has no `ImageProxy.toBitmap()`. `QrScanner.kt` now reads the Y plane and passes it to ZXing `PlanarYUVLuminanceSource`. The next run assembled the APK and failed one unit test: `parseManual` rejected a lowercase `wl1-` code. It now uppercases the code before matching. The run after that fix is the tail below.

Gradle also printed, at configure time: `WARNING: The option setting 'android.aapt2FromMavenOverride=...' is experimental.`

`testDebugUnitTest` XML: `ProtocolTest` tests="7" failures="0" errors="0".

Exact tail of that successful Gradle log:

```text
> Task :app:preDebugUnitTestBuild UP-TO-DATE
> Task :app:javaPreCompileDebugUnitTest UP-TO-DATE
> Task :app:compileDebugKotlin
> Task :app:compileDebugJavaWithJavac NO-SOURCE
> Task :app:dexBuilderDebug
> Task :app:mergeDebugGlobalSynthetics UP-TO-DATE
> Task :app:processDebugJavaRes UP-TO-DATE
> Task :app:mergeDebugJavaResource UP-TO-DATE
> Task :app:bundleDebugClassesToRuntimeJar
> Task :app:mergeProjectDexDebug
> Task :app:bundleDebugClassesToCompileJar
> Task :app:compileDebugUnitTestKotlin UP-TO-DATE
> Task :app:packageDebug
> Task :app:createDebugApkListingFileRedirect UP-TO-DATE
> Task :app:assembleDebug
> Task :app:compileDebugUnitTestJavaWithJavac NO-SOURCE
> Task :app:processDebugUnitTestJavaRes UP-TO-DATE
> Task :app:testDebugUnitTest

BUILD SUCCESSFUL in 31s
41 actionable tasks: 7 executed, 34 up-to-date
```

## Protocol open questions

Copied from PROTOCOL.md:

1. watchOS limits background BLE peripherals. A third-party watch app may have to stay in the foreground, or use a workout / complication session, to keep advertising. That is a product risk for "the watch just works in a pocket".
2. Should `link.ok` wait for a tap on the watch that confirms the fingerprint, instead of accepting as soon as the confirmation code matches?
3. Should notification JSON be AEAD-wrapped with `link_key` so a Just Works bond race does not expose message text to a sniffer who bonded?
4. Dismiss and update sync (the phone telling the watch that a notification was cleared) is not in v1.
5. Advertising interval versus watch battery is unset inside the ranges above.
6. Is one linked phone per watch a hard product rule? v1 assumes yes. A second `link.start` replaces the stored peer.
7. Health records do not yet have a stable `id` separate from `kind` + `ts`. Two samples in the same millisecond would collide.
8. The phone queues 32 notifications across a disconnect. Whether the watch wants a coalesced "you missed N" record instead is undecided.

## Not verified on this VM

- No Android device, emulator, or Apple Watch. The APK was not installed. `adb` was not used.
- BLE scan, connect, service discovery, bonding, hello proofs, notification writes, acks, chunking on a live ATT link, reconnect backoff, and find-device in either direction.
- Camera QR scan, permission denial, and the manual-code screen. Parsing of QR JSON, the `watchlink://` URI, and the `WL1-` code is covered by the unit test only.
- Notification listener access and a real posted notification. The test button uses the same sender interface, and that path was not run on a device.
- Foreground-service behavior, ringtone, and vibration for find-phone.
- EncryptedSharedPreferences against a real Android Keystore. The fallback to app-private preferences is in code and was not exercised.
- Compose layout on a phone.
- Anything on the watch side. There is no watchOS target in this task.

Call audio, SMS sending, and Health Connect writes are stubs on purpose. Health messages are specified only.
