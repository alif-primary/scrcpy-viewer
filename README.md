# Scrcpy Viewer - Android Screen Mirroring via ADB over WiFi

An Android app that uses ADB (Android Debug Bridge) with the scrcpy protocol to view and control another Android phone's screen via WiFi debugging.

## Features

- **WiFi ADB Connection**: Connect to remote Android devices over WiFi using ADB over TCP/IP
- **Pairing Support**: Pair with devices using pairing codes (Android 11+)
- **Screen Mirroring**: View remote device screen in real-time using scrcpy protocol
- **Remote Control**: Send touch events, key events, and text input to the remote device
- **ADB Terminal**: Built-in terminal for executing ADB shell commands
- **Device Management**: Save paired devices, scan network, view device info
- **Stats Overlay**: Display FPS, bitrate, latency, and frame counts during mirroring
- **Multi-arch Support**: ARM64-v8a and ARMv7 architectures

## Prerequisites

### On the Target (Remote) Android Device:

1. **Enable Developer Options**:
   - Settings → About Phone → Tap "Build number" 7 times

2. **Enable Wireless Debugging**:
   - Settings → System → Developer options → Wireless debugging → ON

3. **Pair the Device** (Android 11+):
   - Settings → System → Developer options → Wireless debugging → Pair device with pairing code
   - Note the IP address, port, and pairing code shown

4. **Or Enable ADB over TCP** (Android 10 or rooted):
   - Connect via USB once: `adb tcpip 5555`
   - Then disconnect USB and connect via WiFi: `adb connect <device-ip>:5555`

### On the Development Machine:

- Android Studio (latest version recommended)
- Android SDK with platform-tools (for ADB binary)
- JDK 11 or higher

## Project Structure

```
ScrcpyViewer/
├── app/
│   ├── src/
│   │   ├── main/
│   │   │   ├── java/com/example/scrcpyviewer/
│   │   │   │   ├── MainActivity.kt
│   │   │   │   ├── ScrcpyApplication.kt
│   │   │   │   ├── adb/
│   │   │   │   │   ├── AdbConnection.kt
│   │   │   │   │   ├── AdbCommandManager.kt
│   │   │   │   │   └── AdbProtocol.kt
│   │   │   │   ├── model/
│   │   │   │   │   ├── DeviceInfo.kt
│   │   │   │   │   ├── MirrorStats.kt
│   │   │   │   │   └── ScrcpyConfig.kt
│   │   │   │   ├── scrcpy/
│   │   │   │   │   ├── ScrcpyClient.kt
│   │   │   │   │   └── ScrcpyServerManager.kt
│   │   │   │   ├── service/
│   │   │   │   │   ├── AdbConnectionService.kt
│   │   │   │   │   └── ScrcpyServerService.kt
│   │   │   │   └── ui/
│   │   │   │       ├── AdbTerminalActivity.kt
│   │   │   │       ├── DeviceConnectionActivity.kt
│   │   │   │       └── MirrorActivity.kt
│   │   │   ├── res/
│   │   │   │   ├── drawable/          (vector icons)
│   │   │   │   ├── layout/            (XML layouts)
│   │   │   │   ├── menu/              (menu XML)
│   │   │   │   ├── mipmap-*           (launcher icons)
│   │   │   │   ├── values/            (strings, colors, themes)
│   │   │   │   └── xml/               (config XML)
│   │   │   └── assets/
│   │   │       ├── adb/
│   │   │       │   ├── arm64-v8a/     (ADB binary for 64-bit)
│   │   │       │   └── armeabi-v7a/   (ADB binary for 32-bit)
│   │   │       └── scrcpy-server (scrcpy server)
│   │   └── AndroidManifest.xml
│   ├── build.gradle.kts
│   └── proguard-rules.pro
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/
│   └── wrapper/
│       └── gradle-wrapper.properties
└── README.md
```

## Setup Instructions

### 1. Clone or Copy the Project

Copy the `ScrcpyViewer/` directory to your development machine.

### 2. Add Required Binaries

#### ADB Binary:
Extract the `adb` binary from your Android SDK platform-tools:

- **arm64-v8a**: Copy from `<ANDROID_SDK>/platform-tools/adb` (for 64-bit devices)
- **armeabi-v7a**: Copy from `<ANDROID_SDK>/platform-tools/adb` (for 32-bit devices)

Place them in:
- `app/src/main/assets/adb/arm64-v8a/adb`
- `app/src/main/assets/adb/armeabi-v7a/adb`

Make them executable:
```bash
chmod +x app/src/main/assets/adb/arm64-v8a/adb
chmod +x app/src/main/assets/adb/armeabi-v7a/adb
```

#### scrcpy Server JAR:
Download `scrcpy-server` from the scrcpy releases page:
https://github.com/Genymobile/scrcpy/releases

Place it in:
- `app/src/main/assets/scrcpy-server`

### 3. Open in Android Studio

1. Open Android Studio
2. Select "Open an existing project"
3. Navigate to `ScrcpyViewer/`
4. Wait for Gradle sync to complete

### 4. Build

```bash
# From the project root
./gradlew assembleDebug
```

Or use Android Studio's Build → Make Project / Build → Build Bundle(s) / APK(s)

### 5. Install

```bash
./gradlew installDebug
```

Or drag the APK (`app/build/outputs/apk/debug/app-debug.apk`) to your device.

## Usage

### Connecting to a Device

1. Launch the app
2. On the target device, enable **Wireless Debugging** in Developer options
3. Note the IP address and port (default: 5555)
4. In the app, enter the IP address and port
5. Tap **Connect**
6. If pairing is required, tap **Pair Device** and enter the pairing code

### Starting Screen Mirroring

1. After connecting, tap **Start Mirroring**
2. The remote device's screen will appear in fullscreen mode
3. Use touch gestures to control the remote device:
   - Tap: Single tap
   - Double tap: Show/hide controls
   - Pinch: Zoom (if implemented)
   - Drag: Swipe gestures
4. Use the top control bar to toggle control, rotate, or disconnect

### ADB Terminal

1. Tap the **ADB Terminal** menu item or FAB
2. Type ADB commands (e.g., `devices`, `shell pm list packages`, `logcat`)
3. Use the up/down D-pad keys to navigate command history
4. Quick action buttons for common commands are available

### Example ADB Commands

```
devices                    - List connected devices
connect 192.168.1.100:5555 - Connect to device
shell pm list packages     - List installed packages
shell input keyevent 3     - Press HOME button
shell input tap 500 1000   - Tap at coordinates
shell screencap /sdcard/screen.png - Take screenshot
logcat                     - View device logs
```

## Architecture

### ADB Protocol Layer (`adb/`)
- Implements the ADB wire protocol (CNXN, OPEN, OKAY, WRTE, CLSE, AUTH)
- Handles socket connections to adbd on the remote device
- Supports service connections (shell, sync, etc.)

### scrcpy Layer (`scrcpy/`)
- `ScrcpyServerManager`: Extracts and pushes scrcpy-server JAR to device
- `ScrcpyClient`: Handles video stream decoding (MediaCodec) and control channel
- Uses local server sockets to receive video/control streams from device

### UI Layer (`ui/`)
- `MainActivity`: Main connection screen with device list
- `MirrorActivity`: Fullscreen screen mirroring with touch input
- `DeviceConnectionActivity`: Pairing code entry
- `AdbTerminalActivity`: ADB command terminal

## Limitations

1. **scrcpy Server JAR**: You must manually provide the `scrcpy-server` file. The app cannot download it automatically due to licensing.

2. **ADB Binary**: You must provide the ADB binary for your target architecture. The app will try to use system ADB (Termux) if bundled ADB is not found.

3. **Video Codec**: Currently supports H.264 (AVC) decoding. H.265/HEVC support can be added by changing the MediaCodec mime type.

4. **Android Version**: Requires API 29+ (Android 10). Some features (like WiFi pairing) require Android 11+.

5. **Root Not Required**: The app works without root on devices with WiFi debugging enabled.

## Troubleshooting

### Connection Refused
- Ensure wireless debugging is enabled on the target device
- Check that both devices are on the same WiFi network
- Verify the IP address and port are correct
- Try `adb connect <ip>:5555` from a computer first to verify

### Pairing Failed
- Ensure you're using the correct pairing code and port
- Pairing codes expire quickly - use them immediately
- Android 11+ required for wireless pairing

### No Video / Black Screen
- Ensure scrcpy-server JAR is in assets
- Check that the device supports H.264 hardware decoding
- Look at logcat for MediaCodec errors

### Control Not Working
- Toggle the control button in the mirror interface
- Ensure the device accepts input injection (some work profiles block this)

## License

MIT License

## Acknowledgments

- [scrcpy](https://github.com/Genymobile/scrcpy) - Screen mirroring protocol
- [Android ADB Protocol](https://android.googlesource.com/platform/system/core/+/master/adb) - ADB protocol reference
