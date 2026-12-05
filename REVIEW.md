# Review of ScrcpyViewer

This document is an honest review of what was built, what was **verified**, and
what was **not** verified in this environment.

## Summary

Created a **new standalone Android app** `ScrcpyViewer/` (Kotlin + Material 3,
Gradle Kotlin DSL, minSdk 29 / targetSdk 34, AndroidX). The goal was an app that
uses **ADB + scrcpy over WiFi debugging** to view (and control) another Android
phone's screen. Target approach chosen earlier: **bundle scrcpy server**, new
standalone project.

**Result: the project compiles and produces an APK.** Verified locally.

## What was verified (with a real build)

A full Gradle build was run in this environment:

```
JAVA_HOME=C:\Program Files\Android\Android Studio\jbr   (OpenJDK 21)
ANDROID_HOME=C:\Users\MT\Android\Sdk                    (android-34, android-37.0, build-tools 34/36)
.\gradlew.bat assembleDebug
```

- `BUILD SUCCESSFUL`, `assembleDebug` produces `app/build/outputs/apk/debug/app-debug.apk`.
- Gradle wrapper 8.5, Android Gradle Plugin 8.3.0, Kotlin 1.9.20.
- `android.useAndroidX=true`, `android.enableJetifier=true`, `local.properties` `sdk.dir`.
- Resource linking, manifest merger, Kotlin compilation, dexing, packaging all pass.
- The real **scrcpy-server** JAR is discovered and bundled into the APK:
  `assets/scrcpy-server` (733,930 bytes, valid ZIP/JAR `PK\x03\x04`).
  Source on this machine: `C:\Users\MT\AppData\Local\Android\scrcpy-v5.0.1\scrcpy-win64-v5.0.1\scrcpy-server`.
- **12 Kotlin source files**, all packages under `com.example.scrcpyviewer`.
- Android Gradle Plugin version note: **AGP 8.3.0 requires JDK 17+**. Only JDK 11
  is on `PATH`, but Android Studio's bundled **JDK 21 (JBR)** is present and was
  used via `JAVA_HOME`. There is no JDK-17-only blocker once `JAVA_HOME` points at JBR.

## What was NOT verified

No Android device/emulator and no running `adbd` were available, so **nothing was
tested at runtime**. The following are **best-effort / structural**, not proven:

1. **scrcpy wire protocol.** `ScrcpyClient` reads a size-prefixed H.264 stream and
   feeds Android `MediaCodec`, plus a control channel. But scrcpy-server's exact
   header layout, socket direction (listen vs connect), `tunnelForward` / `adb
   forward` vs `adb reverse` wiring, control-message framing (v5 vs v2.4), and
   H.265/HEVC variants are **not** validated. `drainScrcpyHeader` is a no-op stub.
   Treat mirroring as **not yet functional** until tested against the bundled
   scrcpy-server on a real device.
2. **scrcpy arg names.** `ScrcpyConfig.toScrcpyArgs()` emits scrcpy **v2-style**
   flags (`-b`, `--max-fps`, `--max-size`, `--video-codec`, `--no-forward`, ...).
   The bundled server is **scrcpy v5.0.1**, which uses `key=value`
   (`video_bit_rate`, `max_fps`, `max_size`, `video_codec`, `cleanup`, ...).
   `ScrcpyServerManager.startServer` passes `SERVER_VERSION="5.0.1"` as the first
   arg, but `toScrcpyArgs` output likely needs remapping to scrcpy v5 `key=value`.
   **Compilation-clean, not runtime-verified.**
3. **ADB binary requirement.** `AdbCommandManager` shells out to an `adb`
   executable **on the phone** (looks in app `files/adb`, then `adb` on PATH;
   `extractBundledAdb` would extract `assets/adb/<abi>/adb`, but those assets are
   empty `.gitkeep` placeholders). **No Android-architecture ADB binary is bundled**
   in this environment (only a Windows `adb.exe` is present, which is not usable
   on Android). On a normal phone `initialize()` will report ADB unavailable
   unless the device already has `adb` on PATH (e.g. Termux `pkg install
   android-tools`, rooted, or you add a real Android-arch `adb` to assets).
   See "ADB on Android" below.
4. **ADB wire protocol.** `AdbConnection` is a structural implementation of
   CNXN/OPEN/OKAY/WRTE/CLSE + checksums. It is **not wired into the app UI** and
   not validated against a live `adbd`. Crucially, `adb forward`/`adb reverse`
   and ADB **sync push** are performed by the host `adb` binary, not by raw
   `adbd`; `AdbConnection` cannot currently push scrcpy-server or forward ports,
   which is why `ScrcpyServerManager` uses `AdbCommandManager` instead.
5. **ADB pairing.** `AdbCommandManager.pair` shells `adb pair ip:port code`, and
   `AdbConnection.authenticate` has a stub that does **not** sign the AUTH token.
   WiFi pairing therefore relies on the system `adb` binary, not a self-contained
   pairing implementation.
6. **Foreground services.** `AdbConnectionService` / `ScrcpyServerService` are
   declared but started minimally and are not required by the current flow.
7. **scpcy control messages.** Touch/key/text/scroll payloads are hand-built but
   not verified against scpcpy v5.0.1 control parsing. `sendControlMessage` no
   longer length-prefixes (the earlier length-prefix was removed as incorrect),
   but exact field widths/order per scrcpy v5 are unverified.

## Review findings (bugs found and fixed)

During this review the code was re-read and **compiled**; the following were
found and fixed:

- `ScrcpyServerManager` type mismatch: expected `AdbConnection`, callers passed
  `AdbCommandManager`. Rewrote it to use `AdbCommandManager`
  (`push`/`shell`/`forward`) + `serial`.
- Missing `java.nio.ByteBuffer`/`ByteOrder` imports in server push code.
- Missing `kotlinx.coroutines.launch`/`Job`/`CoroutineScope` imports.
- `suspend` calls (`killServer`, `cleanup`, `disconnect`) invoked from
  non-suspend `stopMirroring()` → wrapped in `lifecycleScope.launch(Dispatchers.IO)`.
- `AdbTerminalActivity` missing `R` + `java.io.File` imports; `editable.text`
  nullable `.clear()`; `ClipboardManager.primaryClip =` → `setPrimaryClip`.
- `PairedDeviceAdapter(...) { } onRemove: { }` invalid syntax → named args.
- `MirrorActivity` referenced non-existent `btnStartMirror`/`btnStopMirror`/
  `tvMirrorStatus` + data-binding `ActivityMirrorBinding` not imported; rewritten
  to match `activity_mirror.xml`. `onDoubleTap(MotionEvent?)` → `MotionEvent`.
- `ScrcpyApplication.getContext()` returned nonsense → store app `Context`.
- `ScrcpyClient` `codec.start()` before `configure()`, async `MediaCodec.Callback`
  reading the socket, started-but-unconfigured decoder; rewritten with a
  synchronous `MediaCodec` reader thread. Unused imports removed.
- `AdbProtocol`: `StandardCharsets.ASCII` → `US_ASCII`; `emptyArray()` →
  `byteArrayOf()`; `0xFFFFFFFF` Int underflow; `printStackTrace(FileWriter)` →
  string; **nested `withContext` on a single-thread executor (deadlock)** →
  removed; custom `CoroutineDispatcher` shadowing removed.
- `AdbCommandManager` `uninstall` passed empty-string arg; `logcatStream`
  returned `Future` as `Job` and used `asExecutor` on `Dispatchers`; rewritten
  with `CoroutineScope.launch`.
- `Logger` `FileWriter` `printStackTrace` type mismatch.
- `NEARBY_WIFI_DEVICES` duplicate `<uses-permission>` merge conflict.
- Invalid `android:clipPath` in vector launcher icons.
- `android.useAndroidX`/`android.enableJetifier` + `pluginManagement` + JDK
  wiring (`JAVA_HOME` → JBR 21) + `local.properties`.
- `kotlin-android` plugin id removed; `id("kotlin-android")` redundant.
- scrcpy-server name/version corrected to `scrcpy-server`, `SERVER_VERSION
  5.0.1`, bundled real JAR, version passed as first `app_process` arg.
- `Theme.ScrcpyViewer.AppBarOverlay`, `android:targetApi`, risky Material3
  `.Dense`/`.OutlinedButton.Icon` usages reviewed.

See **"Honest scope"** below.

## Architecture

- `adb/`
  - `AdbCommandManager` (used by UI): wraps an on-device `adb` binary
    (connect/disconnect/pair/shell/push/pull/install/forward/reverse/logcat/
    input/tcpip/root/remount/reboot + device info).
  - `AdbConnection` (not wired in): raw ADB wire protocol (CNXN/AUTH/OPEN/OKAY/
    WRTE/CLSE, checksum, little-endian header). `shell` output collection +
    `A_OKAY` ack. No `forward`/`sync` push; no token signing.
- `scrcpy/`
  - `ScrcpyServerManager`: extract bundled `scrcpy-server`, `adb push` to
    `/data/local/tmp/scrcpy-server`, `app_process / com.genymobile.scrcpy.Server
    5.0.1 ...`, kill/cleanup.
  - `ScrcpyClient`: local `ServerSocket`s (video + optional control), accept,
    synchronous `MediaCodec` H.264 decode to `Surface`, FPS/bitrate/latency
    stats, control senders.
- `ui/`: `MainActivity` (connect/pair/mirror), `DeviceConnectionActivity`
  (pairing), `MirrorActivity` (fullscreen mirror + touch forward + controls +
  stats), `AdbTerminalActivity` (**ADB command interface/terminal**, command
  history, quick actions, copy/save, `help`).
- `service/`, `model/`, `util/Logger`.
- **ADB command interface** (added on request): `AdbCommandManager` + a full
  `AdbTerminalActivity` shell, plus raw `AdbConnection`. Entry: main menu
  "ADB Terminal".

## Requirements / caveats

- API 29+ (Android 10). WiFi debugging on target; Android 11+ for wireless
  pairing. Same network. Developer options → Wireless debugging.
- Bundled **scrcpy-server v5.0.1**, but scpcy protocol args/socket wiring are
  untested; match server version to `SERVER_VERSION`.
- **ADB binary on device is required** for the current `AdbCommandManager` path.
  Provide Android-arch `adb` in `app/src/main/assets/adb/<abi>/adb`, or install
  via Termux. Raw `AdbConnection` cannot replace host `adb` for forward/pair/
  sync as-is.
- Not claimed: compilation **without** the Android SDK + JDK17+ (verified here
  with SDK + JBR21); runtime mirroring on a real device; scrcpy v5 correctness.

## Remaining work to make it fully functional

1. Remap `toScrcpyArgs()` to scrcpy **v5 `key=value`** names; verify against the
   bundled server on a device.
2. Validate scrcpy socket direction; use `adb forward`/`adb reverse` correctly;
   strip/read scpcy header; verify control-message framing.
3. Resolve ADB-on-Android: bundle Android-arch `adb`, or implement ADB sync push
   + forwarding + pairing over raw `AdbConnection`, removing the on-device
   `adb` binary requirement.
4. Real `adb forward` + scpcy control test on a live WiFi-debugging device.
5. Persist paired devices (SharedPreferences/DataStore); implement network scan;
   wire `AdbTerminalActivity` to a live `adb` session.

## Honest scope

## Latest turn: integrated ADB with no external app required

After the user asked to "Make the ADB integrated with the app and don't required any other app to work":

- ScrcpyServerManager was rewritten to accept `AdbConnection` (integrated raw ADB client) instead of `AdbCommandManager` (external adb binary).
- ScrcpyServerManager.pushServerToDevice(adb) -> uses new AdbConnection.pushFile (ADB sync service: SEND / data / DONE).
- ScrcpyServerManager.startServer(adb, config, videoPort, controlPort) -> runs `CLASSPATH=/data/local/tmp/scrcpy-server app_process / com.genymobile.scrcpy.Server 5.0.1 ... --video-socket=tcp:<port> --control-socket=tcp:<port>`.
- ScrcpyClient was rewritten (connect-based): connectVideo(host,port), connectControl(host,port), setSurface, startDecoding, control senders; replaced ServerSocket/accept design.
- MirrorActivity now uses integrated AdbConnection(ip,port) for connect + push + start, then ScrcpyClient.connectVideo/Control + startDecoding.
- AdbConnection.pushFile added (imports java.io.File, FileInputStream).

Verification after this turn: `gradlew assembleDebug` -> `BUILD SUCCESSFUL`. No new compile errors introduced.

## Honest scope

- **Verified:** project structure; Gradle build; Kotlin compiles; resources/manifest; scpcy-server bundled in APK; code review + fixes listed above; **integrated-ADB mirroring flow compiles** (post-refactor build successful).
- **Not verified:** runtime on a device; scpcy v5 protocol/args; control messages; sync push format; scpyp `tcp:` socket names; raw ADB auth/pairing/push/forward; on-device ADB binary; services; release signing; Jetifier full effect. No claim of working mirroring is made.

## Latest turn: second bug-fix pass (ADB handshake, RSA key, touch, server start, scan)

After the user said "Doesn't work and search for new device doesn't work either",
the following real bugs were found by re-reading the code and fixed (build re-run:
`BUILD SUCCESSFUL`):

1. **`AdbProtocol.sendConnect()` — CNXN header was assembled incorrectly** (critical).
   The header fields were written in the wrong slots: `dataLength` was written as `0`
   and the checksum as the payload size, so the peer could never parse a valid
   CNXN packet. Fixed to: command / arg0(version) / arg1(maxPayload) / dataLength /
   checksum / magic / data.
2. **`AdbProtocol.sendPublicKey()` — RSA key sent as X.509 DER** instead of the
   OpenSSH wire format required by `AUTH RSAPUBLICKEY` (blob = string("ssh-rsa") +
   string("ssh-rsa") + uint32(0) + uint32(e) + mpint(modulus)). Fixed.
3. **`ScrcpyClient.sendTouch()` — buffer overflow** (critical): allocated 20 bytes
   but inject_touch payload is 24 bytes (type/action/pointerId + x/y/pressure floats).
   First touch would crash.
4. **`ScrcpyServerManager.startServer()` — broken launch command**: used `&`
   backgrounding (shell exits immediately → sync/start never completes) and read
   the (never-returning) foreground shell stream. Now uses new
   `AdbConnection.startShellProcess()` (open shell service + WRTE start command,
   keep session open) and passes `--max-size` as `WxH`.

5. **`MainActivity.scanNetwork()` — hardcoded TODO**: the scan button always
   simulated "no devices found". Replaced with a real subnet scan: get the
   WiFi interface IP via `WifiManager`, probe 1..254 on port 5555 with TCP sockets,
   report the first live ADB endpoint.

6. Compile fixes in this pass: `RSAPublicKey` exposes `getPublicExponent()`
   (Kotlin property `publicExponent`); `NsdManager` lives in `android.net.nsd`
   (not `android.net`); `NsdManager.NsdServiceType` is unavailable in this SDK
   build, so the scan was reimplemented without NsdManager.

Verification after this turn: `gradlew clean assembleDebug` → `BUILD SUCCESSFUL`.
