#!/usr/bin/env bash
# S12: display delivery to the registered release build on a rooted emulator (synthetic data only). Same
# start as adb-release-update.sh, on an emulator of its own. No vehicle, ECU or real server.
#
# Usage: adb-release-display.sh <release.apk> <out_dir>
#   ANDROID_SERIAL  optional; anything but an emulator is refused (this uninstalls the app)
# Result: <out_dir>/results.tsv and summary.md; exit 1 when a step FAILed.
set -u
V1=${1:?apk}
OUT=${2:?out dir}
TITLE="Display delivery"
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=adb-release-lib.sh
. "$HERE/adb-release-lib.sh"
# shellcheck source=adb-display-delivery.sh
. "$HERE/adb-display-delivery.sh"

echo ack > "$WORK/mode"
scroll_top; to_meter || abort meter "meter not shown after settings"
display_delivery_checks

c=$(crash_count)
check no_crash 0 "${c:-0}" "crashes of $PKG"
finish
