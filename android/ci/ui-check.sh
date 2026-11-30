#!/usr/bin/env bash
# Runs inside the Android emulator job: walks through the app like a user and
# checks each screen by its visible text. Prints PASS/FAIL lines into the CI log.
set -u
PKG=com.libexil.quakeforge
FAILS=0
dump() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml > ui.xml; }
texts() { grep -o 'text="[^"]*"' ui.xml | grep -v 'text=""' | head -20 | tr '\n' ' '; echo; }
tap_text() {   # tap the centre of the first element whose text is exactly $1
  dump
  local xy
  xy=$(python3 - "$1" <<'PY'
import re, sys
xml = open("ui.xml", encoding="utf-8", errors="ignore").read()
for m in re.finditer(r'text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    if m.group(1) == sys.argv[1]:
        x1, y1, x2, y2 = map(int, m.groups()[1:])
        print((x1 + x2) // 2, (y1 + y2) // 2); break
PY
)
  if [ -z "$xy" ]; then echo "FAIL: no element with text '$1'"; FAILS=$((FAILS+1)); return; fi
  adb shell input tap $xy
}
expect() {     # name, regex that must appear in the visible texts
  sleep 6; dump
  echo "---- $1: $(texts)"
  if grep -qE "$2" ui.xml; then echo "PASS: $1"; else echo "FAIL: $1 (expected /$2/)"; FAILS=$((FAILS+1)); fi
}
adb install -r -g android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb logcat -c
adb shell am start -n $PKG/.MainActivity
sleep 45
expect "start on quake list" 'text="Showing [0-9]'

# the reported bug: list -> details -> mini map -> Map tab -> tap "Quakes"
adb shell am start -n $PKG/.MainActivity --es event_key __latest__
expect "details opened" 'text="Local time"'
adb shell input tap 160 300
expect "mini map opens the Map tab" 'text="Details"'
tap_text "Quakes"
expect "Quakes tab works after map" 'text="Showing [0-9]'

# plain tab switching in every direction
tap_text "Map";      expect "Map tab" 'quakes · past'
tap_text "Settings"; expect "Settings tab" 'text="Earthquake notifications"'
tap_text "Quakes";   expect "back to Quakes from Settings" 'text="Showing [0-9]'
tap_text "Map";      expect "Map again" 'quakes · past'
tap_text "Quakes";   expect "back to Quakes from Map" 'text="Showing [0-9]'

# map -> details -> back -> Quakes
tap_text "Map"; sleep 3
adb shell am start -n $PKG/.MainActivity --es event_key __latest__
expect "details over map" 'text="Local time"'
adb shell input keyevent KEYCODE_BACK
expect "back returns to map" 'quakes · past'
tap_text "Quakes";   expect "Quakes after map/details/back" 'text="Showing [0-9]'

adb exec-out screencap -p > final.png
echo "================ why the app process exited (if it did) ================"
adb shell dumpsys activity exit-info $PKG | grep -E "reason=|description=|timestamp=|importance=" | head -24
echo "================ crash buffer ================"
adb logcat -b crash -d | tail -60
echo "================ process deaths ================"
adb logcat -d -v brief | grep -E "ActivityManager.*(quakeforge|Killing|died)|lowmemorykiller|lmkd.*kill|Fatal signal" | tail -20
echo "================ QuakeForge log ================"
adb logcat -d -v brief | grep -E "QF\.|AndroidRuntime: (FATAL|java)|FATAL" | grep -v "MapJS.*diag" | tail -40
echo "================ RESULT: $FAILS failure(s) ================"
exit $FAILS
