<div align="center">

[![Latest release](https://img.shields.io/github/v/release/denissteinhorst/thor-player)][releases]
[![License](https://img.shields.io/badge/license-GPL--3.0--or--later-blue)](LICENSE)
![Android 13 or later](https://img.shields.io/badge/Android-13%2B-green)

</div>

# Thor Player

> **A music player for the two screens of the [AYN Thor](https://www.ayntec.com/products/ayn-thor).**
> Listen to internet radio or play music from a folder on your handheld. Browse on one screen and use the other as a touchpad, or let both screens light up with the music.
>
> [Download the APK][apk] · [Release notes][releases]

## What you can do

- Browse radio stations in a carousel, save favorites and switch between a station’s streams.
- Pick a music folder using Android’s folder picker. Browse folders and tracks, save favorite tracks and return to the last local track.
- Pick a music visualizer and color profile for each screen. On supported AYN Thor firmware, the analog-stick lights can react to the music, too.
- Swipe up with three fingers on the touchpad to turn **Party mode** on and down to turn it off. **Quiet mode** puts a clock on the top screen and lets you dim it after a delay.
- Move one finger in a circle on the touchpad to change volume. Pull its handle up a little for quick actions or all the way up for settings.

## Install on your Thor

1. [Download `thor-player.apk`][apk] on your Thor and open it.
2. If Android asks, allow your browser or file manager to install apps from that source. Return to the APK and confirm the installation.
3. Open **Thor Player**. Tap the folder icon to choose local music, or pick a radio station.

Thor Player is designed for the AYN Thor and requires Android 13 or later. Android asks for microphone permission when you enable audio-reactive effects because the system visualizer requires it. Radio streams connect directly to their providers. Local files stay on your device.

For updates, open **Einstellungen** → **Hilfe und Updates** → **Nach Updates suchen**. You can also install new releases from GitHub over the previous official APK. Android keeps your settings and favorites when the signing certificate matches.

## Build from source

Use JDK 17 and Android SDK Platform 34. From the repository root, run `./gradlew assembleDebug`. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. See [Build and release](docs/BUILD-AND-RELEASE.md) for signing and release preparation.

## License

Copyright © 2026 Denis Steinhorst and Thor Player contributors. Thor Player is free software under the [GNU General Public License, version 3 or later](LICENSE), with [additional terms under Section 7](ADDITIONAL_TERMS). See [other license notices](THIRD_PARTY_NOTICES) for the existing 0BSD files and bundled libraries.

[apk]: https://github.com/denissteinhorst/thor-player/releases/latest/download/thor-player.apk
[releases]: https://github.com/denissteinhorst/thor-player/releases/latest
