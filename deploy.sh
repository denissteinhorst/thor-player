#!/bin/sh
# Baut die App, installiert sie per ADB und startet sie neu.
set -e
# Mac: Homebrew-JDK verwenden, falls vorhanden (unter Linux kommt der JDK-Pfad aus ~/.gradle/gradle.properties)
MAC_JDK=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
[ -d "$MAC_JDK" ] && export JAVA_HOME="$MAC_JDK"
# adb aus dem Android-SDK nehmen, falls es nicht im PATH liegt
if ! command -v adb >/dev/null 2>&1; then
    for sdk in "$ANDROID_HOME" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
        [ -n "$sdk" ] && [ -x "$sdk/platform-tools/adb" ] && PATH="$sdk/platform-tools:$PATH" && break
    done
fi
cd "$(dirname "$0")"
./gradlew assembleDebug -q
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop dev.steinhorst.thorplayer
adb shell am start -n dev.steinhorst.thorplayer/.LaunchActivity
