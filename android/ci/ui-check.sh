#!/usr/bin/env bash
# Runs inside the Android emulator job: opens the Map tab, screenshots it and
# dumps the map's JavaScript log so rendering problems are visible in CI.
set -u
PKG=com.libexil.quakeforge
adb install -r -g android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb logcat -c
adb shell am start -n $PKG/.MainActivity --es qf_tab map
sleep 50
adb exec-out screencap -p > map-tab.png
echo "================ QuakeForge log ================"
adb logcat -d -v brief | grep -E "QF\.|chromium|cr_|WebView|AndroidRuntime|FATAL" | tail -150
echo "================ screenshot analysis ================"
python3 android/ci/describe_png.py map-tab.png
