#!/usr/bin/env bash
# Runs inside the emulator job: model test on internet photos + end-to-end overlay test (photos and video).
set -x
OUT=ci-out; mkdir -p "$OUT"
PKG=com.satr.blur
adb wait-for-device
adb shell getprop ro.build.version.sdk
adb shell wm size
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
# The emulator's home app (Pixel Launcher) ANRs in the background on CI even before Satter runs,
# and its dialog covers the screen. It isn't needed here: disable it and hide background ANR dialogs.
adb shell settings put secure anr_show_background 0
adb shell settings put global hide_error_dialogs 1
adb shell pm disable-user --user 0 com.google.android.apps.nexuslauncher || true
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c

# ---- push the downloaded test media into the app's private folder files/samples
adb shell run-as $PKG mkdir -p files/samples
for f in media/*.jpg media/*.mp4; do
  [ -f "$f" ] || continue
  b=$(basename "$f")
  adb push "$f" /data/local/tmp/"$b" > /dev/null
  adb shell run-as $PKG cp /data/local/tmp/"$b" files/samples/"$b"
done
adb shell run-as $PKG ls files/samples

# ---- 1) model test (instrumented)
adb shell am instrument -w -r $PKG.test/androidx.test.runner.AndroidJUnitRunner | tee "$OUT/instrument.txt"
for f in $(adb shell run-as $PKG ls files/test-out | tr -d '\r'); do
  adb exec-out run-as $PKG cat "files/test-out/$f" > "$OUT/engine_$f"
done

# ---- 2) end to end: accessibility overlay + screen capture, over a screen with a playing video and photos
adb shell settings put secure enabled_accessibility_services $PKG/$PKG.SatrAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell appops set $PKG PROJECT_MEDIA allow
sleep 3
adb shell am start -n $PKG/.MainActivity --ez autostart true
sleep 6
python3 ci/tap_text.py "Start now|START NOW|Start|Share screen|ابدأ الآن" || true
sleep 15
python3 ci/tap_text.py "Wait" 1 || true
adb exec-out screencap -p > "$OUT/e2e_01_main_running.png"
adb shell am start -n $PKG/.DemoActivity
sleep 45
python3 ci/tap_text.py "Wait" 1 || true
adb shell screenrecord --time-limit 150 /sdcard/demo.mp4 &
REC=$!
sleep 4
adb exec-out screencap -p > "$OUT/e2e_02_video_top.png"
sleep 12
adb exec-out screencap -p > "$OUT/e2e_03_video_later.png"
for i in 1 2 3 4; do  # scroll, then two shots 10 s apart at the same place (flicker check)
  adb shell input swipe 540 1800 540 700 700
  sleep 15
  python3 ci/tap_text.py "Wait" 1 > /dev/null 2>&1 || true
  adb exec-out screencap -p > "$OUT/e2e_scroll_${i}_a.png"
  sleep 10
  adb exec-out screencap -p > "$OUT/e2e_scroll_${i}_b.png"
done
wait $REC
adb pull /sdcard/demo.mp4 "$OUT/e2e_demo.mp4"
adb shell am start -n $PKG/.MainActivity
sleep 3
adb exec-out screencap -p > "$OUT/e2e_09_main_status.png"
# how often the system complained (ANR) during the whole run
adb logcat -d | grep -E "ANR in|isn't responding" > "$OUT/anr.txt" || true
adb logcat -d -s Satr:V AndroidRuntime:E DEBUG:V libc:V > "$OUT/logcat.txt"

grep -q "OK (" "$OUT/instrument.txt" || { echo "INSTRUMENTED TEST FAILED"; exit 1; }
