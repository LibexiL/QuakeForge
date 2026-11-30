#!/usr/bin/env bash
# Runs inside the Android emulator job. Exercises the map screens and dumps
# screenshots-as-text, visible UI text and the app log into the CI output.
set -u
PKG=com.libexil.quakeforge
shot() {   # name
  adb exec-out screencap -p > "$1.png"
  echo "================ $1 ================"
  python3 android/ci/describe_png.py "$1.png"
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && adb shell cat /sdcard/ui.xml \
    | grep -o 'text="[^"]*"' | grep -v 'text=""' | head -25 | tr '\n' ' '; echo
}
adb install -r -g android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb logcat -c
adb shell am start -n $PKG/.MainActivity --es qf_tab map
sleep 50
shot map-tab
# details of the newest quake -> tap the mini map -> back
adb shell am start -n $PKG/.MainActivity --es event_key __latest__
sleep 12
shot details-1
adb shell input tap 160 300
sleep 12
shot map-tab-from-details      # expect: the Map tab with this quake's card
adb shell am start -n $PKG/.MainActivity --es event_key __latest__
sleep 10
adb shell input keyevent KEYCODE_BACK
sleep 8
shot back-from-details
adb shell input swipe 160 500 160 150 400
sleep 3
shot details-2-scrolled
echo "================ QuakeForge log ================"
adb logcat -d -v brief | grep -E "QF\.|AndroidRuntime|FATAL|chromium.*(crash|gone|lost)" | grep -v "QF.MapJS.*diag" | tail -80
