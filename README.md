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

The app's interface is in German.

### Updates

Thor Player asks GitHub for a new release when it starts and shows a notification if there is one. You can also open **Einstellungen** → **Hilfe und Updates** → **Nach Updates suchen**. There the app downloads the new APK, checks it against the checksum GitHub publishes and hands it to Android, which asks you to confirm the installation. Nothing installs on its own. Installing a newer release by hand works too. Android keeps your settings and favorites because every official release is signed with the same key.

### Verify your download

| | |
|---|---|
| **Signing certificate SHA-256** | `5024e58a7704ba8477f7122561235c699e9329d6b1b53af5dfec7307457ca6ee` |
| **APK checksum** | `thor-player.apk.sha256` in each [release][releases] |

```sh
shasum -a 256 thor-player.apk
apksigner verify --print-certs thor-player.apk
```

## Permissions and privacy

No tracking, no analytics, no accounts.

| Permission | Used for |
|---|---|
| Internet | Radio streams and the GitHub update check and download. Stations connect you directly to their provider, and some streams are unencrypted HTTP. |
| Microphone | Android requires it for the system visualizer. The app analyzes its own playback for the visual effects and stick lights and does not record the microphone. |
| Notifications | The hint that a new version is available. You can decline it. |
| Install apps | Handing a downloaded update to Android's installer. Android asks you once to allow it. |

Music folders are chosen with Android's folder picker, so the app needs no storage permission and your files stay on your device.

## Compatibility

Made for the AYN Thor with Android 13 or later. The stick lights depend on the Thor's firmware allowing apps to control the LEDs; without it everything else still works. Station streams are run by their broadcasters and can change or disappear.

## Bugs and support

Thor Player is a hobby project. It is not developed as actively as [Back Button Hero](https://github.com/denissteinhorst/thor-back-button-hero), but I use it myself and fix things. If something breaks, please open a [GitHub issue](https://github.com/denissteinhorst/thor-player/issues) with your Thor model, firmware and app version and the steps to reproduce it. And if you like the app, a star is welcome.

## Build from source

Use JDK 17 and Android SDK Platform 34. From the repository root, run `./gradlew assembleDebug`. The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. See [Build and release](docs/BUILD-AND-RELEASE.md) for signing and release preparation.

## License

Copyright © 2026 Denis Steinhorst and Thor Player contributors. Thor Player is free software under the [GNU General Public License, version 3 or later](LICENSE), with [additional terms under Section 7](ADDITIONAL_TERMS). See [other license notices](THIRD_PARTY_NOTICES) for the existing 0BSD files and bundled libraries.

[apk]: https://github.com/denissteinhorst/thor-player/releases/latest/download/thor-player.apk
[releases]: https://github.com/denissteinhorst/thor-player/releases/latest
