<div align="center">

# 🎵 Auxio-TS

### Local music playback for Android car head units

A free, open-source music player designed for driving, based on the [Auxio](https://github.com/OxygenCobalt/Auxio) project.

[![Latest Release](https://img.shields.io/github/v/release/cbkii/Auxio-TS?label=Latest%20Release&color=blue)](https://github.com/cbkii/Auxio-TS/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/cbkii/Auxio-TS/total?color=brightgreen)](https://github.com/cbkii/Auxio-TS/releases)
![Android](https://img.shields.io/badge/Android-10+-3DDC84?logo=android&logoColor=white)
![Architecture](https://img.shields.io/badge/Architecture-ARM64-blue)
[![Licence](https://img.shields.io/badge/Licence-GPLv3-orange)](LICENSE)

### [⬇️ Download latest APK](https://github.com/cbkii/Auxio-TS/releases/latest)

[🎛️ Settings guide](docs/SETTINGS_GUIDE.md) · [📦 All releases](https://github.com/cbkii/Auxio-TS/releases) · [🐛 Report an issue](https://github.com/cbkii/Auxio-TS/issues)

</div>

---

## 🚗 About

Auxio-TS brings the simplicity of Auxio to Android car head units.

Enjoy your own music collection with large touchscreen controls, flexible startup options, offline playback and integration with compatible vehicle dashboards.

Developed primarily for **Topway TS18 Android head units**, with support for standard Android media controls.

## ✨ Features

### 🚘 Designed for driving

- Landscape interface with large touch controls.
- Left-hand and right-hand drive layouts.
- Quick access to playback, queue, library and settings.
- Movable floating controls over navigation and other apps.
- Customisable colours, album artwork and audio visualiser.

### 📁 Music library

- Play music from internal storage, SD cards and USB drives.
- Browse by artist, album, genre, folder or playlist.
- Automatically detect compatible USB storage.
- Include or exclude individual music folders.
- Support multiple genres per song.
- Generate playlists by decade and recently added music.

### 🎧 Playback

- Restore your previous queue and playback position.
- Shuffle your queue or songs with matching genres.
- Adjust volume automatically using ReplayGain metadata.
- Control playback through compatible launchers and media buttons.
- Keep music playing while using other apps.

### ⚡ Startup and performance

- Resume playback while the music library loads.
- Open directly to the Now Playing screen.
- Automatically prepare or play music when the device starts.
- Start with floating controls only.
- Adjust scanning, caching and background activity.

### 🔊 Navigation audio

When paired with [Organic Maps In-Car](https://github.com/cbkii/organicmaps), Auxio-TS automatically lowers music during spoken directions and restores it afterwards.

Choose how much music remains audible during navigation.

| Setting | Value |
|---|---|
| Default music volume during guidance | 12% |
| Adjustable range | 5–40% |
| Settings location | Playback & audio → Navigation |

Lower values make spoken directions easier to hear.

---

## 📥 Installation

| Requirement | Details |
|---|---|
| Operating system | Android 10+ |
| Architecture | ARM64 |
| Primary device | Topway TS18 |
| Package name | `com.tw.media` |
| Root access | Optional |
| Internet connection | Not required for local playback |

1. Download the [latest APK](https://github.com/cbkii/Auxio-TS/releases/latest).
2. Install the APK and open Auxio-TS.
3. Grant the requested music and storage permissions.
4. Select your music folder.
5. Allow the initial library scan to finish.

You are ready to play music.

> [!IMPORTANT]
> The original Topway music app can remain installed. Auxio-TS uses a separate package and does not require changes to the original app.

### 📂 Choosing a music source

| Source | Recommended use |
|---|---|
| **Direct** | Select a known music folder on internal or removable storage. |
| **File picker** | Select a folder using Android's built-in file browser. |
| **System** | Use the music library already indexed by Android. |

If your head unit has a missing or incomplete file picker, try **Direct** mode.

Optional root-assisted storage access is available for compatible rooted devices.

### ⚙️ Recommended setup

| Setting | Recommended starting value |
|---|---|
| Head unit landscape mode | On |
| Startup scanning | Manual / cache-first |
| Automatic reloading | Off |
| Launch to Now Playing | On |
| When the head unit starts | Prepare music in background |
| Launcher integration | Generic DoFun media |
| Floating controls | Optional |
| Visualiser | Optional |

See the [complete settings guide](docs/SETTINGS_GUIDE.md) for more options.

---

## 🔗 Companion apps

Auxio-TS works independently or alongside these projects.

| App | Integration |
|---|---|
| [🚘 TS18 Launcher](https://github.com/cbkii/ts-theme) | Dashboard playback controls, track information and album artwork. |
| [🗺️ Organic Maps In-Car](https://github.com/cbkii/organicmaps) | Automatic music volume adjustment during navigation. |

## ℹ️ Compatibility

Standard music playback does not require root, Magisk or LSPosed.

Some advanced features depend on the device, Android version and manufacturer firmware.

- Topway and DoFun launcher widgets may behave differently between devices.
- Removable storage availability may vary during startup.
- Floating controls require permission to display over other apps.
- Fast Resume requires accessible music files and a saved playback session.

An optional LSPosed bridge is available for specific legacy Topway integrations. Most users do not need it.

> [!WARNING]
> **Upgrading from an older TESTING build?**
>
> Back up your playlists, favourites and settings first. Older builds with version code `2100000000` require a one-time downgrade that preserves app data. Cancel the installation if it requests data removal.

---

## 🐛 Support and feedback

Found a problem? [Open an issue](https://github.com/cbkii/Auxio-TS/issues/new).

Please include:

- Device model and Android version.
- Auxio-TS version.
- Music storage location and source mode.
- Steps to reproduce the problem.
- Relevant screenshots or diagnostic reports.

## 🛠️ Developer documentation

- [Project scope](docs/PRODUCT_SCOPE.md)
- [Architecture](docs/ARCHITECTURE.md)
- [Development and testing](docs/DEVELOPMENT.md)
- [TS18 installation and compatibility](docs/TS18_INSTALLATION_CONSTRAINTS.md)
- [Physical device testing](docs/TS18_RUNTIME_VALIDATION.md)
- [Release workflow](docs/RELEASE_WORKFLOW.md)

---

## ❤️ Credits and licence

Auxio-TS is an independent adaptation of **[Auxio](https://github.com/OxygenCobalt/Auxio)**, created by Alexander Capehart (OxygenCobalt) and maintained with contributions from the open-source community.

The original project provides the foundation for music playback, library management and much of the application interface.

Please visit and support the original project.

**[🎵 Original Auxio project](https://github.com/OxygenCobalt/Auxio)**

Licensed under the [GNU General Public License v3.0 or later](LICENSE).

[Copyright notices](NOTICE)
