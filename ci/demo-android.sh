#!/usr/bin/env bash
# Records the Android demo on the emulator, one clip per step (see docs/demo-src/plan_android.json).
set -x
OUT=demo-rec; mkdir -p "$OUT"
PKG=com.satr.blur
adb wait-for-device
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
# The emulator's home app (Pixel Launcher) ANRs in the background on CI even before Satter runs,
# and its dialog covers the screen. It isn't needed here: disable it and hide background ANR dialogs.
adb shell settings put secure anr_show_background 0
adb shell settings put global hide_error_dialogs 1
adb shell pm disable-user --user 0 com.google.android.apps.nexuslauncher || true
adb shell run-as $PKG mkdir -p files/samples
for f in media/*.jpg media/*.mp4; do
  [ -f "$f" ] || continue; b=$(basename "$f")
  adb push "$f" /data/local/tmp/"$b" > /dev/null; adb shell run-as $PKG cp /data/local/tmp/"$b" files/samples/"$b"
done
adb shell settings put secure enabled_accessibility_services $PKG/$PKG.SatrAccessibilityService
adb shell settings put secure accessibility_enabled 1
adb shell appops set $PKG PROJECT_MEDIA allow
adb shell am start -n $PKG/.MainActivity; sleep 6
python3 ci/tap_text.py "Wait" 1 || true

tap() { python3 ci/tap_text.py "$1" 3 || true; sleep "${2:-1.2}"; }
rec_start() { adb shell screenrecord --size 540x1200 --bit-rate 6000000 --time-limit "$2" /sdcard/"$1".mp4 & REC=$!; sleep 1; }
rec_end() { wait $REC; adb pull /sdcard/"$1".mp4 "$OUT/$1.mp4"; python3 ci/tap_text.py "Wait" 1 > /dev/null 2>&1 || true; }

# 1 settings screen
rec_start s1 13
sleep 2; adb shell input swipe 540 1900 540 900 1500; sleep 2.5; adb shell input swipe 540 1900 540 900 1500; sleep 2.5
adb shell input swipe 540 700 540 2000 1200; sleep 1
rec_end s1
# 2 targets
rec_start s2 11
sleep 1; tap ".*الرجال" 1.6; tap ".*الرجال" 1.4; tap ".*الإيحائي" 1.6; tap ".*الإيحائي" 1.4
rec_end s2
# 3 scope + style
adb shell input swipe 540 1700 540 1000 800; sleep 1
rec_start s3 14
sleep 1; tap "الوجه فقط" 1.6; tap "الشاشة كاملة" 1.6; tap "الجسم" 1.4; tap "بكسلة" 1.6; tap "لون مصمت" 1.6; tap "ضبابي" 1.4
rec_end s3
# 4 strictness
adb shell input swipe 540 1800 540 1000 800; sleep 1
rec_start s4 10
sleep 1; python3 ci/tap_id.py $PKG:id/strictness 0.5 0.1; sleep 2; python3 ci/tap_id.py $PKG:id/strictness 0.1 0.8; sleep 2; python3 ci/tap_id.py $PKG:id/strictness 0.8 0.5; sleep 2
rec_end s4
# 5 start
adb shell input swipe 540 700 540 2100 600; sleep 0.5; adb shell input swipe 540 700 540 2100 600; sleep 1
rec_start s5 14
sleep 1; tap "تشغيل ستر" 3; python3 ci/tap_text.py "Start now|START NOW|Start|Share screen|ابدأ الآن" 2 || true; sleep 8
rec_end s5
# 6 over another screen: video + photos (the emulator analyses a frame in several seconds)
rec_start s6 70
sleep 1; adb shell am start -n $PKG/.DemoActivity; sleep 66
rec_end s6
# 7 scrolling
rec_start s7 60
sleep 2; adb shell input swipe 540 1900 540 900 900; sleep 20; adb shell input swipe 540 1900 540 900 900; sleep 22
rec_end s7
# 8 change style live
rec_start s8 60
sleep 1; adb shell am start -n $PKG/.MainActivity; sleep 2; adb shell input swipe 540 1700 540 1000 800; sleep 1.5
tap "بكسلة" 2; adb shell am start -n $PKG/.DemoActivity; sleep 45
rec_end s8
ls -la "$OUT"
