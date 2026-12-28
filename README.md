<div align="center">

<img src="icon.svg" alt="AI Hub Icon" width="96" />

# AI Hub Android

[![Download APK](https://img.shields.io/badge/Download-APK-blue?logo=android&style=for-the-badge)](https://github.com/simintzisxaris/ai-hub/releases/latest)
[![License](https://img.shields.io/badge/License-Apache_2.0-green.svg)](LICENSE)

A secure, privacy-focused native Android client for accessing DeepSeek, ChatGPT, Claude, and Gemini.

</div>

## Motivation

AI Hub started as a personal project after trying to install official AI assistant apps on a de-Googled device running **CalyxOS** without Google Play Services. Rather than depending on Google distribution channels or installing multiple heavy apps that take up storage and resources, the goal was to create a single, lightweight client that runs smoothly even on older hardware—tested on a 2019 **Realme 5** with Google services disabled.

What began as a simple tool for personal use gradually grew as security hardening, process/WebView isolation, and native file handling were added to keep the device both safe and practical. Drawing on a hobbyist background in computing and programming—and with the AI assistants themselves helping refine and audit the code along the way—the project was structured and shared as open source for anyone seeking a self-contained, privacy-conscious way to use these services. While there are obviously still many aspects to improve and evolve before the app can be considered truly mature, I consider version 1.0.0 a good starting point for now.

## Features

- **Multi-Service AI Hub:** Seamlessly switch between DeepSeek, ChatGPT, Claude, and Gemini in a single privacy-isolated client.
- **Strict WebView Isolation:** Enforced HTTPS-only navigation, domain allowlists, third-party cookies disabled, mixed content blocked, and zero local file/content access.
- **Secure Native Downloads:**
  - Full support for Blob and HTTPS downloads directly to the Android `Download/` directory.
  - Automatic duplicate numbering (`file (1).ext`) without overwriting.
  - Multi-hop redirect validation preventing session cookie leaks.
- **Advanced JavaScript Bridge:** Communicates exclusively with main-frame allowlisted origins via AndroidX `WebMessageListener` with generation-binding concurrency protection.
- **Zero Telemetry:** No third-party SDKs, tracking libraries, analytics, or advertising. All browsing data can be wiped at any time with one tap.
- **Edge-to-Edge Experience:** Full support for modern Android Edge-to-Edge displays and soft keyboards (Android 10 through Android 17 / API 29–37).

## Screenshots

<p align="center">
  <img src="screenshots/Screenshot_2026-12-01-05-29-58-49.jpg" width="165" alt="AI Hub Screenshot 1" />
  <img src="screenshots/Screenshot_2026-12-01-05-30-27-26.jpg" width="165" alt="AI Hub Screenshot 2" />
  <img src="screenshots/Screenshot_2026-12-01-05-30-52-79.jpg" width="165" alt="AI Hub Screenshot 3" />
  <img src="screenshots/Screenshot_2026-12-01-05-31-11-87.jpg" width="165" alt="AI Hub Screenshot 4" />
  <img src="screenshots/Screenshot_2026-12-01-05-31-25-76.jpg" width="165" alt="AI Hub Screenshot 5" />
</p>

## Installation

Download the latest signed release APK (`aihub-v*.apk`) directly from the [Releases](https://github.com/simintzisxaris/ai-hub/releases/latest) page and install it on your Android device.

## Permissions

- `INTERNET`: Required to connect to the supported AI web services.
- `RECORD_AUDIO`: Required for voice input features (requested at runtime only when initiating voice mode).
- `MODIFY_AUDIO_SETTINGS`: Required for the underlying Chromium WebRTC audio stack.

## Building from Source

```
./gradlew assembleRelease
```
The unsigned release APK will be located at app/build/outputs/apk/release/app-release-unsigned.apk.

