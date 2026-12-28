<a id="readme-top"></a>

<!-- SHIELDS -->
<div align="center">

[![Latest release][release-shield]][release-url]
[![License][license-shield]][license-url]

![Platform][platform-shield]
![Min SDK][minsdk-shield]
![Runtime dependencies][deps-shield]

<br />

<img src="docs/assets/launcher-icon.png" alt="Thor Player app icon" width="160" />

</div>

# Thor Player

> [!NOTE]
> **A music player for the two screens of the [AYN Thor](https://www.ayntec.com/products/ayn-thor).**
> Listen to internet radio or play music from a folder. Browse on one screen and use the other as a
> touchpad, or let both screens light up with the music.
> <ins>No rooting needed. Free and open source.</ins>
>
> I don't earn anything from this app. If it helps you, a [star on GitHub](https://github.com/denissteinhorst/thor-player) would mean a lot.
>
> [Download the latest release][release-url] · [Download the APK][apk]

## What you can do

- Browse radio stations in a carousel, save favorites and switch between a station’s streams.
- Pick a music folder using Android’s folder picker. Browse folders and tracks, save favorite tracks and return to the last local track.
- Pick a music visualizer and color profile for each screen. On supported AYN Thor firmware, the analog-stick lights can react to the music, too.
- Swipe up with three fingers on the touchpad to turn **Party mode** on and down to turn it off. **Quiet mode** puts a clock on the top screen and lets you dim it after a delay.
- Move one finger in a circle on the touchpad to change volume. Pull its handle up a little for quick actions or all the way up for settings.

## Is it safe?

- **Open source.** Every line is in this repository, and releases are built by GitHub Actions from this code.
- **No tracking.** No analytics, no telemetry, no accounts.
- **Network.** Radio streams from their providers, and GitHub for update checks and downloads.
- **Microphone permission, no recording.** Android requires it for the system visualizer. The app analyzes its own playback only.
- **Your files stay on your device.** Music folders are chosen with Android's folder picker.
- **Easy to undo.** Uninstall the app and everything is gone.

Details: [Permissions & privacy](#permissions--privacy) · [Verify your download](#verify-your-download)

## Compatibility

Made for the AYN Thor with Android 13 or later. The stick lights depend on the Thor's firmware allowing apps to control the LEDs; without it everything else still works. Station streams are run by their broadcasters and can change or disappear. The app's interface is in German.

## Installing

This isn't on the Play Store. Grab the latest APK from [Releases](../../releases),
[verify it](#verify-your-download), install it, then:

1. If Android asks, allow your browser or file manager to install apps from that source.
2. Open **Thor Player**. Tap the folder icon to choose local music, or pick a radio station.
3. Allow notifications if you want update alerts.

Thor Player asks GitHub for a new release when it starts and shows a notification if there is one. You can also open **Einstellungen** → **Hilfe und Updates** → **Nach Updates suchen**. There the app downloads the new APK, checks it against the checksum GitHub publishes and hands it to Android, which asks you to confirm the installation. Nothing installs on its own. Installing a newer release by hand works too. Android keeps your settings and favorites because every official release is signed with the same key.

### Verify your download

Every release is signed with the same key, and GitHub shows a SHA-256 checksum next to each file.

| | |
|---|---|
| **Signing certificate SHA-256** | `5024e58a7704ba8477f7122561235c699e9329d6b1b53af5dfec7307457ca6ee` |
| **APK checksum** | shown next to the file in each [release](../../releases), and in `thor-player.apk.sha256` |

Check the file before installing:

```sh
shasum -a 256 thor-player.apk
```

To check the signing key (`apksigner` is part of the Android SDK build tools):

```sh
apksigner verify --print-certs thor-player.apk
```

The certificate digest it prints must match the one above. An update signed with
a different key will not install over the existing app. If Android refuses an
update, don't force it. Open an issue instead.

## Permissions & privacy

<details>
<summary>Which permissions does the app use, and why?</summary>

| Permission | Used for |
|---|---|
| Internet | Radio streams and the GitHub update check and download. Stations connect you directly to their provider, and some streams are unencrypted HTTP. |
| Microphone | Android requires it for the system visualizer. The app analyzes its own playback for the visual effects and stick lights and does not record the microphone. |
| Notifications | The hint that a new version is available. You can decline it. |
| Install apps | Handing a downloaded update to Android's installer. Android asks you once to allow it. |

</details>

<details>
<summary>What network connections does the app make?</summary>

Radio stations connect you directly to their provider; some streams are unencrypted HTTP. For updates the app asks the GitHub Releases API and, if you choose to update, downloads the APK and checks it against the published checksum. The receiving server sees the usual connection data such as your IP address. The app has no analytics or telemetry.

</details>

**Removing it completely:** uninstall the app. Its settings and favorites go with it.

## Troubleshooting & support

- **"App not installed"** over a self-built or earlier test version: uninstall it first. This deletes its favorites and settings.
- **No update notification:** check the notification permission. You can always check under **Einstellungen** → **Hilfe und Updates**.
- **A station stays silent:** streams are run by the broadcasters and can change. Try another stream of the station.

For bugs or ideas, open a [GitHub Issue](https://github.com/denissteinhorst/thor-player/issues).
Include your Thor model, firmware version, app version and the steps to reproduce the problem.
There is no guaranteed response time.

## Building from source

```sh
./gradlew assembleDebug
```

Requires JDK 17 and the Android SDK (platform 34). `minSdk` is 33 (Android 13).

## Project documentation

- [Build and release guide](docs/BUILD-AND-RELEASE.md)
- [Release notes](docs/release-notes)

## About this project

This app was built with AI assistance, using Anthropic's Claude Code (Sonnet 5.5, Sonnet 5.6 and Opus 5.5) and OpenAI's Codex (GPT-5.6 Sol)
as the coding tools. The app icon was
likewise created with AI assistance. As a full-stack software engineer with several years of
professional experience, I put it together quickly, tested it on my own AYN Thor and use it myself,
and I fix bugs as I find them. It is not developed as actively as
[Back Button Hero](https://github.com/denissteinhorst/thor-back-button-hero). It is a hobby project and may
contain bugs; see [Troubleshooting & support](#troubleshooting--support) for how to report one and what
support to expect.

## Third-party licenses

The release APK contains Kotlin's standard library and JetBrains' annotations (Apache-2.0). A few
source files are additionally available under 0BSD. Details: [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES).

## License

Thor Player is free software. It is licensed under the [GNU General Public License v3.0 or later](LICENSE)
(GPL-3.0-or-later): you may use, study, share and change it, and every copy or modified version
you pass on must stay under the same license and come with its source code.

[ADDITIONAL_TERMS](ADDITIONAL_TERMS) adds terms under section 7 of the GPL. If you
distribute the app or a modified version:

- Keep the attribution **"Based on Thor Player by Denis Steinhorst"** with a link to this repository wherever your version shows its license information, and keep all copyright notices.
- Mark modified versions as different from the original; never present them as the original or as
  an official release.
- Use your own name, logo and app icon (see [Trademark](#trademark)), and your own Android
  application ID.

## Trademark

The name "Thor Player", the logo and the app icon identify the original project and are not covered
by the open source license. Forks and modified versions must use a different name, logo and app icon.

<!-- SHIELD DEFINITIONS -->
[release-shield]: https://img.shields.io/github/v/release/denissteinhorst/thor-player?style=for-the-badge
[release-url]: https://github.com/denissteinhorst/thor-player/releases/latest
[apk]: https://github.com/denissteinhorst/thor-player/releases/latest/download/thor-player.apk
[license-shield]: https://img.shields.io/github/license/denissteinhorst/thor-player?style=for-the-badge
[license-url]: https://github.com/denissteinhorst/thor-player/blob/main/LICENSE
[platform-shield]: https://img.shields.io/badge/platform-Android-3DDC84?style=for-the-badge&logo=android&logoColor=white
[minsdk-shield]: https://img.shields.io/badge/min%20SDK-33%20(Android%2013)-3DDC84?style=for-the-badge
[deps-shield]: https://img.shields.io/badge/runtime%20dependencies-none-success?style=for-the-badge
