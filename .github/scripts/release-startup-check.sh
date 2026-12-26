#!/usr/bin/env bash
# Runs on a booted emulator: installs the minified release build (R8, like the published APK),
# opens every screen that needs no second phone, and fails on any crash.
set -euo pipefail
PKG=com.pcl.app
fail() {
  echo "::error title=Release startup check::$1"
  adb logcat -d -b crash | tail -60 || true
  adb logcat -d | grep -E "PCL|AndroidRuntime" | tail -60 || true
  exit 1
}
alive() {
  adb shell pidof "$PKG" >/dev/null || fail "$1: the app is not running"
  if adb logcat -d -b crash | grep -q "$PKG"; then fail "$1: the app crashed"; fi
}
chmod +x gradlew
./gradlew --no-daemon assembleRelease
adb root >/dev/null; sleep 3; adb wait-for-device
adb install -r app/build/outputs/apk/release/app-release.apk
adb logcat -c; adb logcat -b crash -c
adb shell am start -W -n "$PKG/.MainActivity"
sleep 6; alive "First start without permissions"
for p in BLUETOOTH_CONNECT POST_NOTIFICATIONS READ_PHONE_STATE ANSWER_PHONE_CALLS CALL_PHONE READ_CONTACTS; do
  adb shell pm grant "$PKG" "android.permission.$p"
done
for role in gateway remote; do
  adb shell am force-stop "$PKG"
  adb shell "mkdir -p /data/data/$PKG/shared_prefs"
  adb shell am start -W -n "$PKG/.MainActivity"
  sleep 3; alive "Home before the $role link"
  adb shell am start-foreground-service -n "$PKG/.LinkService" -a com.pcl.app.START \
    --es role "$role" --es device 02:00:00:11:22:33
  sleep 8; alive "Link service as $role"
  adb shell dumpsys activity services "$PKG" | grep -q "isForeground=true" || fail "The $role link is not in the foreground"
  adb shell svc bluetooth disable; sleep 4; adb shell svc bluetooth enable; sleep 6; alive "Bluetooth switched off and on as $role"
  if [ "$role" = gateway ]; then
    adb emu gsm call 59991111; sleep 4; alive "SIM call ringing on the Gateway"
    adb emu gsm accept 59991111 || true; sleep 2
    adb emu gsm cancel 59991111; sleep 4; alive "SIM call ended on the Gateway"
  fi
  adb shell am start -W -n "$PKG/.MainActivity" --es open_tab calls
  sleep 4; alive "Calls"
  adb shell am startservice -n "$PKG/.LinkService" -a com.pcl.app.STOP
  sleep 2; alive "Stop as $role"
done
adb shell am start -n "$PKG/.IncomingCallActivity"
sleep 3; alive "Incoming call screen with no call"
echo "Release build started, linked, handled a SIM call and opened every screen."
