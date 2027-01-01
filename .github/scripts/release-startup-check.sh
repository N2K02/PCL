#!/usr/bin/env bash
# Runs on a booted emulator: installs the minified release build (R8, like the published APK),
# opens every screen that needs no second phone, and fails on any crash.
set -euo pipefail
PKG=com.pcl.app
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="${RUNNER_TEMP:-/tmp}/pcl-reliability"
reliability() { python3 "$HERE/reliability_smoke.py" "$@"; }
reliability self-test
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
if adb shell dumpsys package "$PKG" | grep -q "rikka.shizuku.ShizukuProvider"; then
  fail "Manual-only telecom app must not register the Shizuku provider"
fi
adb logcat -c; adb logcat -b crash -c
reliability start "$PKG" "$OUT" cold-start
sleep 1; alive "First start without permissions"
for p in BLUETOOTH_CONNECT POST_NOTIFICATIONS READ_PHONE_STATE ANSWER_PHONE_CALLS CALL_PHONE READ_CONTACTS; do
  adb shell pm grant "$PKG" "android.permission.$p"
done
for role in gateway remote; do
  adb shell am force-stop "$PKG"
  # Synthetic role-only setup on this disposable emulator; permissions were granted above.
  # Start the real unlocked Home dashboard without creating a fake Bluetooth connection.
  printf '<?xml version="1.0" encoding="utf-8"?><map><string name="role">%s</string><boolean name="migrated_from_callcompanion" value="true" /></map>' "$role" > "$OUT/role.xml"
  adb push "$OUT/role.xml" /data/local/tmp/pcl-fixture-role.xml >/dev/null
  adb shell "mkdir -p /data/data/$PKG/shared_prefs; cp /data/local/tmp/pcl-fixture-role.xml /data/data/$PKG/shared_prefs/pcl.xml; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/shared_prefs/pcl.xml; chmod 660 /data/data/$PKG/shared_prefs/pcl.xml; restorecon /data/data/$PKG/shared_prefs/pcl.xml"
  reliability start "$PKG" "$OUT" "cold-$role"
  sleep 1; alive "Home before the $role link"
  reliability screen "$PKG" "$OUT" "home-$role" Connection "Ready to connect" Start Stop
  if [ "$role" = gateway ]; then
    reliability appearance "$PKG" "$OUT" home-dark-large Connection "Ready to connect" Start Stop
    reliability palettes "$PKG" "$OUT" home-palettes Connection "Ready to connect" Start Stop
  fi
  adb shell am start-foreground-service -n "$PKG/.LinkService" -a com.pcl.app.START \
    --es role "$role" --es device 02:00:00:11:22:33
  sleep 8; alive "Link service as $role"
  reliability screen "$PKG" "$OUT" "running-$role" Connection Start Stop
  adb shell dumpsys activity services "$PKG" | grep -q "isForeground=true" || fail "The $role link is not in the foreground"
  adb shell svc bluetooth disable; sleep 4; adb shell svc bluetooth enable; sleep 6; alive "Bluetooth switched off and on as $role"
  if [ "$role" = gateway ]; then
    adb emu gsm call 59991111; sleep 4; alive "SIM call ringing on the Gateway"
    adb emu gsm accept 59991111 || true; sleep 2
    adb emu gsm cancel 59991111; sleep 4; alive "SIM call ended on the Gateway"
  fi
  adb shell am start -W -n "$PKG/.MainActivity" --es open_tab calls
  sleep 4; alive "Calls"
  if [ "$role" = remote ]; then
    reliability screen "$PKG" "$OUT" "calls-$role" Keypad Recents Contacts
  else
    reliability screen "$PKG" "$OUT" "calls-$role"
  fi
  reliability tap "$PKG" Settings
  reliability screen "$PKG" "$OUT" "settings-$role" Settings "Manage your connection" Permissions
  reliability tap "$PKG" Permissions
  reliability screen "$PKG" "$OUT" "permissions-$role" Permissions "Phone role" Gateway Remote
  if [ "$role" = gateway ]; then
    reliability appearance "$PKG" "$OUT" permissions-dark-large Permissions "Phone role" Gateway
  fi
  reliability tap "$PKG" Settings
  if [ "$role" = gateway ]; then
    reliability appearance "$PKG" "$OUT" settings-dark-large Settings "Manage your connection" Permissions
    reliability tap "$PKG" "About & updates"
    reliability screen "$PKG" "$OUT" updates-manual "About & updates"
    adb shell uiautomator dump /sdcard/pcl-updates.xml >/dev/null
    if adb shell cat /sdcard/pcl-updates.xml | grep -q "Automatic installation (Shizuku)"; then
      fail "Unreservable telecom app exposed automatic installation"
    fi
    adb shell input keyevent KEYCODE_BACK
    sleep 2
  fi
  reliability tap "$PKG" Quit
  reliability quiet "$PKG" "$OUT" "quit-$role"
  if adb logcat -d -b crash | grep "$PKG" >/dev/null; then fail "Quit crashed as $role"; fi
done
adb shell am start -n "$PKG/.IncomingCallActivity"
sleep 3; alive "Incoming call screen with no call"
echo "Release build started, linked, handled a SIM call and opened every screen."
