#!/usr/bin/env bash
# Sets a booted emulator (google_apis image, rootable) to Japanese: the UI scripts look for the Japanese texts,
# and the app follows the language of the device. Restarts the Android framework once.
set -euo pipefail
serial=$(adb get-serialno)
case "$serial" in emulator-[0-9]*) ;; *) echo "emulator-japanese: emulator only (got: $serial)" >&2; exit 2;; esac
prop() { adb shell getprop "$1" 2>/dev/null | tr -d '\r'; }
# adbd restarts for this, and around a restart of the framework it may drop the connection for a moment.
as_user() {
  for _ in 1 2 3 4 5; do
    timeout 60 adb wait-for-device || true
    if adb "$1" >/dev/null; then sleep 3; timeout 60 adb wait-for-device; return; fi
    sleep 3
  done
  echo "emulator-japanese: adb $1 failed" >&2; return 1
}
as_user root
adb shell "setprop persist.sys.locale ja-JP; stop; setprop sys.boot_completed 0; start"
for _ in $(seq 60); do
  sleep 3
  [ "$(prop sys.boot_completed)" = 1 ] && adb shell pm path android >/dev/null 2>&1 && break
done
[ "$(prop sys.boot_completed)" = 1 ] || { echo "emulator-japanese: the framework did not come back" >&2; exit 1; }
as_user unroot
locale=$(adb shell am get-config 2>/dev/null | tr -d '\r' | grep -m1 -o 'ja-rJP' || true)
[ "$locale" = ja-rJP ] || { echo "emulator-japanese: the language is still not Japanese" >&2; exit 1; }
echo "emulator-japanese: ja-JP"
