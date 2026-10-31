#!/bin/sh
# Baut die App, installiert sie per ADB und startet sie neu.
set -e
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
cd "$(dirname "$0")"
./gradlew assembleDebug -q
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am force-stop dev.steinhorst.thorplayer
adb shell am start -n dev.steinhorst.thorplayer/.LaunchActivity
