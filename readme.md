# Rec2PC

A lightweight, accessibility-friendly Android client designed to periodically record short audio clips in the background and stream them over a local Wi-Fi network (IPv4/IPv6) to a companion PC server for real-time audio analysis and home automation triggers.

## Key Features

- **Scheduled Background Monitoring:** Automatically records audio during configured active hours (e.g., overnight) using an Android Foreground Service with a partial wake lock.
- **TalkBack-First UI:** Simple, single-screen Jetpack Compose interface with clear semantic labels, live status announcements, and large touch targets.
- **Zero-Disk Audio Privacy:** Audio is captured in memory (`16kHz`, 16-bit PCM Mono), transmitted via HTTP POST, and immediately discarded without saving recordings to storage.
- **Battery-Aware Sleep Mode:** Supports server-instructed sleep intervals (`SLEEP:<minutes>`) to pause recording for the rest of the night once an automation trigger completes.
- **Dual-Stack Network Support:** Works seamlessly with both IPv4 and IPv6 endpoints over LAN.

## Configuration

Place a `config.json` file inside the app's external files directory (`/sdcard/Android/data/com.nvdath.rec2pc/files/config.json`):

```json
{
  "pc_ip": "YOUR_PC_IPV4_OR_IPV6",
  "pc_port": <port>,
  "secret_key": "YOUR_SHARED_SECRET",
  "start_hour": <start_hour>,
  "end_hour": <stop_hour>,
  "record_seconds": <a short time for record>,
  "interval_seconds": <between record round>
}
```

### Deploying Config via ADB

```bash
adb shell am force-stop com.nvdath.rec2pc
adb push config.json /sdcard/Android/data/com.nvdath.rec2pc/files/config.json
adb shell cat /sdcard/Android/data/com.nvdath.rec2pc/files/config.json
```

## Build

This project is built with Kotlin, Jetpack Compose, and Gradle. Push commits to `main` to trigger automated APK builds via GitHub Actions.
