#!/usr/bin/env bash
set -uo pipefail

mkdir -p artifacts/device

echo "=== Waiting for full Android boot ==="
adb wait-for-device
for _ in $(seq 1 90); do
  BOOT="$(adb shell getprop sys.boot_completed | tr -d '\r')"
  if [ "$BOOT" = "1" ]; then
    break
  fi
  sleep 2
done
adb shell wm dismiss-keyguard || true
adb shell input keyevent 82 || true
adb shell settings put global window_animation_scale 0 || true
adb shell settings put global transition_animation_scale 0 || true
adb shell settings put global animator_duration_scale 0 || true

echo "=== Recording emulator details ==="
{
  echo "model=$(adb shell getprop ro.product.model | tr -d '\r')"
  echo "android_release=$(adb shell getprop ro.build.version.release | tr -d '\r')"
  echo "sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
  echo "size=$(adb shell wm size | tr -d '\r')"
  echo "density=$(adb shell wm density | tr -d '\r')"
  echo "webview=$(adb shell dumpsys webviewupdate 2>/dev/null | grep -i 'Current WebView package' | tr -d '\r' || true)"
  echo "real_apps=$(adb shell pm list packages | grep -E 'settings|deskclock|contacts|calendar|documentsui|dialer' | tr '\r\n' ' ' || true)"
} | tee artifacts/device/device_info.txt

echo "=== Installing fake target apps + FreePilot debug + androidTest ==="
adb install -r -g "$(find testapps/fake-youtube/build/outputs/apk/debug -maxdepth 1 -name '*.apk' | head -n1)"
adb install -r -g "$(find testapps/fake-brave/build/outputs/apk/debug -maxdepth 1 -name '*.apk' | head -n1)"
adb install -r -g "$(find testapps/fake-chrome/build/outputs/apk/debug -maxdepth 1 -name '*.apk' | head -n1)"
adb install -r -g "$(find testapps/fake-instagram/build/outputs/apk/debug -maxdepth 1 -name '*.apk' | head -n1)"
adb install -r -g "$(find testapps/fake-apps/build/outputs/apk/debug -maxdepth 1 -name '*.apk' | head -n1)"
APP_APK="$(find app/build/outputs/apk/debug -maxdepth 1 -name '*.apk' | head -n1)"
TEST_APK="$(find app/build/outputs/apk/androidTest/debug -maxdepth 1 -name '*.apk' | head -n1)"
adb install -r -g "$APP_APK"
adb install -r -g "$TEST_APK"

echo "=== Enabling accessibility service and runtime permissions ==="
adb shell appops set com.zohaib.freepilotlive SYSTEM_ALERT_WINDOW allow || true
adb shell appops set com.zohaib.freepilotlive MANAGE_EXTERNAL_STORAGE allow || true
adb shell pm grant com.zohaib.freepilotlive android.permission.POST_NOTIFICATIONS || true
adb shell pm grant com.zohaib.freepilotlive android.permission.RECORD_AUDIO || true
adb shell pm grant com.zohaib.freepilotlive android.permission.READ_MEDIA_IMAGES || true
adb shell pm grant com.zohaib.freepilotlive android.permission.READ_CONTACTS || true
adb shell settings put secure enabled_accessibility_services com.zohaib.freepilotlive/com.mobilerun.portal.service.MobilerunAccessibilityService
adb shell settings put secure accessibility_enabled 1
sleep 4

adb shell dumpsys accessibility > artifacts/device/accessibility_before.txt || true
adb shell ime list -s > artifacts/device/ime_list.txt || true
adb logcat -c || true
adb logcat -v threadtime > artifacts/device/logcat.txt &
LOGCAT_PID=$!

echo "=== Running FreePilotE2ETest ==="
set +e
timeout -k 15 840 adb shell am instrument -w -r \
  -e class com.mobilerun.portal.geminilive.FreePilotE2ETest \
  com.zohaib.freepilotlive.test/androidx.test.runner.AndroidJUnitRunner \
  | tee artifacts/device/instrumentation.txt
INSTR_RC=$?
# Never re-enable set -e here: when instrumentation crashes/hangs there is no
# summary line, grep exits 1, and set -e would kill the script before the
# summary annotation below is emitted (that hid the real failure twice).
set +e

echo "=== Instrumentation summary (failure visibility) ==="
echo "instrumentation_rc=$INSTR_RC"
grep -E "FAILURES!!!|OK \(|Tests run|Time:" artifacts/device/instrumentation.txt || true
grep -B2 -A12 -E "^[0-9]+\) |AssertionError|FAILURE" artifacts/device/instrumentation.txt | head -120 || true
FAIL_SUMMARY="$(grep -E "FAILURES!!!|OK \(|Tests run" artifacts/device/instrumentation.txt 2>/dev/null | head -3 | tr '\n' ' ' || true)"
if [ -z "$FAIL_SUMMARY" ]; then
  FAIL_SUMMARY="NO SUMMARY LINE (rc=$INSTR_RC, crash/hang/timeout) last tests: $(grep -E 'INSTRUMENTATION_STATUS: test=' artifacts/device/instrumentation.txt 2>/dev/null | tail -3 | tr '\n' ' ' || true)"
fi
FAIL_DETAIL="$(grep -A6 -E "^[0-9]+\) |AssertionError" artifacts/device/instrumentation.txt 2>/dev/null | head -40 | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}' || true)"
if [ -z "$FAIL_DETAIL" ]; then
  FAIL_DETAIL="$(tail -40 artifacts/device/instrumentation.txt 2>/dev/null | sed 's/%/%25/g' | awk '{printf "%s%%0A", $0}' || true)"
fi
echo "::error title=E2E summary::rc=$INSTR_RC ${FAIL_SUMMARY} ${FAIL_DETAIL:0:3000}"
{
  echo "## E2E instrumentation (rc=$INSTR_RC)"
  echo '```'
  grep -E "FAILURES!!!|OK \(|Tests run|Time:" artifacts/device/instrumentation.txt || echo "NO SUMMARY LINE"
  grep -B2 -A12 -E "^[0-9]+\) |AssertionError|FAILURE" artifacts/device/instrumentation.txt | head -120 || true
  echo "--- tail ---"
  tail -60 artifacts/device/instrumentation.txt || true
  echo '```'
} >> "${GITHUB_STEP_SUMMARY:-/dev/null}" || true

echo "=== Collecting device artifacts ==="
adb shell screencap -p /sdcard/final_screen.png || true
adb pull /sdcard/final_screen.png artifacts/device/final_screen.png || true
adb shell uiautomator dump /sdcard/final_ui.xml || true
adb pull /sdcard/final_ui.xml artifacts/device/final_ui.xml || true
adb shell dumpsys accessibility > artifacts/device/accessibility_after.txt || true
adb pull /sdcard/Android/data/com.zohaib.freepilotlive/files/fp_test_artifacts artifacts/device/per_test || true
kill "$LOGCAT_PID" || true

if [ "$INSTR_RC" -ne 0 ] || grep -qE "FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_RESULT: shortMsg=|Process crashed" artifacts/device/instrumentation.txt; then
  echo "::error::Android E2E instrumentation tests failed"
  exit 1
fi
if ! grep -qE "OK \([0-9]+ tests?\)" artifacts/device/instrumentation.txt; then
  echo "::error::Instrumentation did not report OK summary"
  exit 1
fi
