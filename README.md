![OpenADBHelper](docs/poster.png)

# OpenADBHelper

> **Status: Experimental / Beta** — This project is under active development. Many features (especially virtual-display app streaming, overlay resizing/snapping, and Android-version-specific workarounds) are still experimental and not yet fully stable on all devices.

Android-to-Android ADB & Scrcpy companion app for wireless/USB debugging, per-app streaming, One UI / DeX-style floating overlay windows, and a taskbar Phone App Drawer.

## Download & Install
Normal users can download the latest APK directly from **[GitHub Releases](https://github.com/bravoyush/OpenADBHelper/releases)** (`open_adb_helper_v1.0.apk`) and install it on Android 5.0+ (API 21+).

## Screenshots
| Connect & Theme Screen | QR Pairing | Floating App Drawer |
| :---: | :---: | :---: |
| ![Connect Screen](docs/screenshots/connect_screen.png) | ![QR Pairing](docs/screenshots/qr_pair.png) | ![App Drawer](docs/screenshots/app_drawer.png) |

| Overview | Apps | Files |
| :---: | :---: | :---: |
| ![Overview](docs/screenshots/tab_overview.png) | ![Apps](docs/screenshots/tab_apps.png) | ![Files](docs/screenshots/tab_files.png) |

| Processes | Display & Stream Settings |
| :---: | :---: |
| ![Processes](docs/screenshots/tab_processes.png) | ![Display](docs/screenshots/tab_display.png) |

## Features
- **Wireless & USB-C ADB**: Pair via QR code, pairing code, mDNS discovery, IP:Port, or direct USB OTG, with multi-device switching.
- **Scrcpy Mirroring & Per-App Streams**: Fullscreen virtual display, OS Freeform windows, Mini Desktop multi-stream, and floating System Overlay windows (`OverlayStreamService`).
- **One UI Pill & DeX-Style Overlay**: Minimal pill handle with pop-up controls, toggleable traditional title bar, 4-corner & 4-edge ghost-outline resizing, edge/corner snapping, screen off/on toggle, and dead-center wake/unlock prompt.
- **Phone App Drawer**: Dedicated **App Drawer** launcher shortcut (`PhoneAppsDrawerShortcut`) with independent per-app launch profiles (Flex Mode on by default) and auto-reconnect.
- **Themes**: Auto / Dark / Light modes, Material You dynamic colors (Android 12+), and built-in color presets.
- **Multi-Language Support**: System Default (follows device language) plus in-app switching across English, 简体中文 (Chinese), Español (Spanish), हिन्दी (Hindi), 日本語 (Japanese), and Français (French).
- **External Integration API**: Exported `StreamLaunchActivity` (`adbhelper://stream`, `adbhelper://drawer`), `StreamControlReceiver` broadcasts, and read-only `AdbHelperProvider` (`content://com.github.adbhelper.provider/...`).

## Building
Open `OpenAdbHelper/` in Android Studio or build via Gradle:

```bash
cd OpenAdbHelper
gradle assembleDebug
```

## Credits & Attribution
This project is a **clean-room implementation** inspired by and referencing the original Chinese ADB Helper project by **didjdk**:
- Original project: https://github.com/didjdk/adbhelper

This clean-room implementation was created for two main reasons:
1. **Language Accessibility**: The original app is only in Chinese, so this rebuild provides a full English UI.
2. **Expanded Scrcpy Features**: Getting more capabilities out of `scrcpy`, especially custom display controls, per-app virtual-display streaming, One UI / DeX overlay windows, and the floating Phone App Drawer.

Additional features, UI redesigns, themes, and multi-device support were built on top of that foundation.
