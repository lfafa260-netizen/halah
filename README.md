# Halah VXP Emulator

[![Build](https://github.com/lfafa260-netizen/halah/actions/workflows/build-apk.yml/badge.svg)](https://github.com/lfafa260-netizen/halah/actions/workflows/build-apk.yml)
[![Latest release](https://img.shields.io/github/v/release/lfafa260-netizen/halah?label=latest%20release)](https://github.com/lfafa260-netizen/halah/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-5.0%2B-brightgreen.svg)](#installation)

> Run classic MediaTek MRE games (`.vxp` / `.axf`) from the feature-phone era directly on Android — with a virtual screen, a virtual keypad, synthesized MIDI music, and persistent guest storage.

## Overview

**MRE** (MediaTek Runtime Environment) powered thousands of games and applications on MTK feature phones — Nokia Asha and Series 30+ devices, Alcatel, Walton, Symphony, and many others. MRE apps are native ARM binaries (`.vxp` ELF files, sometimes compressed, and `.axf` executables) that call the platform through `vm_*` APIs. None of them can run on modern Android phones.

**Halah** is a from-scratch emulator for the platform: a native C ARM/Thumb interpreter and guest-memory engine (`app/src/main/cpp`) behind a thin JNI bridge, plus a Kotlin reimplementation of the MRE runtime (boot protocol, dynamic linking, graphics layers, audio, file system, and events). No external emulator cores.

## Features

- **Native C execution engine** — the ARMv5TE/Thumb-1 interpreter and sparse guest RAM run in compiled C (-O3) for near-full-speed emulation; Kotlin keeps the UI, the `.vxp` loader and the `vm_*` host services. The C engine is host-testable (`app/src/main/cpp/tests/engine_test.c`) and shares no code with external emulator cores.
- **Complete boot support** — ELF `ET_EXEC`/`ET_DYN` loading with dynamic relocations, entry-point discovery (`e_entry`, `gcc_entry`, `vm_main`), the firmware 5-word boot block, and a protected `vm_get_sym_entry` resolver slot.
- **Every package layout** — plain ELF, the VRE 1.x flat layout (RO/RW scatter + BSS zero-fill), the Gameloft-style compressed layout (zlib-compressed RO/RW streams, raw LZMA1), and whole-stream containers (zlib, gzip, LZMA, XZ, raw deflate).
- **Resources** — `.vm_res` directory parsing (absolute and section-relative offsets), standalone `.res` archives, and resource-name resolution from the guest's own screen-size data.
- **Graphics** — the firmware canvas model from MREmu: `MTKCANVAS`-signed canvases with per-frame properties, frame- and format-aware blits (RGB565/888/ARGB/PARGB), global and per-layer clip rectangles, two-colour rect fills, ellipse/polygon/gradient drawing, UCS-2/ANSI text, transparency and per-layer alpha composition. Compositing and RGB565 blits/fills run in native C (`engine_compose`/`engine_blit565`/`engine_fill565`), and every format-converting blit runs MREmu's own C++ `master_blt` (vendored in `app/src/main/cpp/mremu/`). Host drawing uses a dirty-rect shadow buffer synced to guest RAM in bulk, and only changed screen rows are uploaded per frame, keeping frame rates smooth.
- **Audio** — a built-in Standard MIDI File synthesizer (soft-clip saturation instead of harsh clipping), WAV decoding to PCM with proper stereo-to-mono downmix, and MP3/AMR/OGG/AAC playback through the system media player. Background music and one-shot sound effects run on independent channels so effects never cut off the music. The full `vm_audio_*` / `vm_midi_*` surface is implemented: play by bytes, by file path, by resource id or provider; mixed background play with looping; pause/resume/stop; beeps and duration queries.
- **Persistent guest filesystem** — the `vm_file_*` API is backed by app storage, so save games and settings survive between sessions.
- **Input** — a feature-phone keypad (LSK/RSK soft keys, D-pad, OK, digits, `*`, `#`, Call/End) plus pen events, delivered through the same callback protocol as the firmware.
- **Diagnostics** — an emulator log panel that stays hidden during gameplay and appears while paused, a per-game info dialog (format, segments, RAM tag, screen hints), and a demo keypad mode that needs no game file.
- **Interface** — always-light Material 3 design: white cards, soft blue-grey background, teal accents and rounded keypad keys, with a large uncropped game screen.

## Installation

1. Download the latest APK from [Releases](https://github.com/lfafa260-netizen/halah/releases/latest).
2. Allow installation from unknown sources when prompted (Android 5.0 or newer required; the APK is debug-signed for testing).
3. Install it, add a game, and play.

## Usage

1. Tap **Import Folder Game** and pick the folder that contains your `.vxp`/`.axf` games (subfolders included). Every game in the folder is listed with its package name and icon, J2ME-Loader style. Folders can be managed (added/removed) via **Kelola Folder Game**.
2. Tap the game in your library to launch it.
3. Play with the on-screen keypad. The buttons above the keypad pause, restart, or exit the game. The **Emulator Log** panel is hidden while you play; pause the game to reveal it, and copy its text when reporting a problem.

The first frame of a game can take a moment to appear while its resources load and decompress. After that, rendering is real-time.

### Keypad mapping

| Key | Role |
| --- | --- |
| **LSK / RSK** | Left/right soft keys (menu / back in most games) |
| **D-pad ▲ ▼ ◀ ▶** | Navigation / movement |
| **OK** | Confirm / select |
| **0–9, \*, #** | Numeric keys |
| **Call** (green) / **End** (red) | Call / End keys, as on the original phones |

## Building from source

Requirements: JDK 17, Android SDK Platform 35 and Build-Tools 35, Android NDK 27.0.12077973, CMake 3.22.1, Gradle 8.9. The native engine in `app/src/main/cpp` builds for `armeabi-v7a`, `arm64-v8a` and `x86_64`.

```bash
# Once, if the wrapper is missing:
gradle wrapper --gradle-version 8.9 --distribution-type bin

./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

CI builds the APK on every push and publishes it to Releases on every `v*` tag.

## Compatibility & limitations

Halah is **experimental**. Many titles render and play; not every game will. Known gaps include video playback, 3D graphics, and network APIs (currently stubbed), and the CPU interpreter implements the common ARM/Thumb subset — unsupported instructions are logged and skipped rather than crashing.

If a game fails or stays black, open the **Emulator Log** panel, copy the log text, and include it in a [new issue](https://github.com/lfafa260-netizen/halah/issues) together with your device model, Android version, the Halah version, and the game file name and size.

## Contributing

Contributions are welcome. Please open a pull request against `main` with a clear description of the change. For bug reports, use the issue template and include the emulator log — it usually pinpoints the failing API or instruction immediately.

## License & credits

Released under the **GNU General Public License v3.0** — see [LICENSE](LICENSE) for details.

The `.vxp` package format, compressed layouts, and boot protocol were reverse-engineered with the help of the open-source VxpEmu and MREmu projects. LZMA/XZ decompression uses [XZ for Java](https://tukaani.org/xz-java/) (public domain). Game files are **not** included in this repository or its releases; all game titles and trademarks belong to their respective owners.
