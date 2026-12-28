# Build and release

Thor Player builds with JDK 17, Android SDK Platform 34 and Build Tools 34.0.0. Configure the SDK with `ANDROID_HOME` or `sdk.dir` in the ignored `local.properties`.

## Sign

Use the same dedicated Thor Player signing key for every official APK. Android compares the new APK’s signing certificate with the installed one before installing an update. Debug builds use a separate key.

Set these environment variables from local credential storage or the CI secret store:

- `RELEASE_KEYSTORE_PATH` points to the PKCS#12 keystore outside this checkout.
- `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD` come from the same key setup.

Keep a recoverable encrypted backup of the keystore and its credentials before publishing. Without the release key, installed copies cannot update in place. To configure GitHub Actions, add the same three credentials as repository secrets, plus `RELEASE_KEYSTORE_BASE64` containing the base64-encoded keystore. Keep those values out of the repository.

The official signing certificate has SHA-256 fingerprint
`5024e58a7704ba8477f7122561235c699e9329d6b1b53af5dfec7307457ca6ee`.
The release workflow verifies this fingerprint before creating a draft.

Run:

```sh
./gradlew :app:lintRelease :app:testReleaseUnitTest :app:assembleRelease
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify --print-certs app/build/outputs/apk/release/app-release.apk
```

With no signing variables set, Gradle produces an unsigned release build. A signed local build can be installed from the APK. When switching between development and official builds of the same package, Android requires the existing package to be uninstalled first. That also removes its app data.

## Draft and publish

1. Bump `versionName` as `major.minor.patch` and increase `versionCode` in `app/build.gradle.kts`.
2. Write `docs/release-notes/v<versionName>.md`; the workflow uses it as the release text.
3. Commit the source for that exact build and push its `v<versionName>` tag. The workflow verifies the tag, builds and signs the app, and creates a draft GitHub Release.
4. Review the draft, its source tag and the certificate for `thor-player.apk`. Publish it when ready.
5. Check the [latest download](https://github.com/denissteinhorst/thor-player/releases/latest/download/thor-player.apk) and update an older signed APK from **Hilfe und Updates**. That flow uses the public GitHub Releases API and needs a published, stable release with the APK under its fixed asset name.

The tag must point to the source used to build the APK. If the private development history includes assets absent from the distributable app, publish from the reviewed source snapshot and keep the development history private.
