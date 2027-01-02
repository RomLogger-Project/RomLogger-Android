# shellcheck shell=bash
# S4-A4: UI helpers for adb-lifecycle.sh (sourced). Same approach as adb-smoke.sh
# (uiautomator dump + input tap, no instrumentation). adb-smoke.sh keeps its own copy so the
# #39 fix there is not disturbed. Requires: OUT, PKG, ACT, RESULTS.

record() { printf '%s\t%s\t%s\n' "$1" "$2" "${3:-}" | tee -a "$RESULTS"; }
sh_adb() { adb shell "$@" 2>/dev/null | tr -d '\r'; }

dump_ui() { # -> $OUT/ui-last.xml
  # One adb call: this runs several hundred times per test.
  adb exec-out "rm -f /sdcard/rl-ui.xml; uiautomator dump /sdcard/rl-ui.xml >/dev/null 2>&1; cat /sdcard/rl-ui.xml 2>/dev/null" > "$OUT/ui-last.xml.new" 2>/dev/null
  [ -s "$OUT/ui-last.xml.new" ] || return 1
  mv "$OUT/ui-last.xml.new" "$OUT/ui-last.xml"
}

# find_node <mode> <text>: mode = exact|prefix|regex. Prints "x y" of the node center.
find_node() {
  python3 - "$OUT/ui-last.xml" "$1" "$2" <<'PY'
import re, sys, xml.etree.ElementTree as ET
path, mode, want = sys.argv[1:4]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(1)
for n in root.iter("node"):
    for t in (n.get("text") or "", n.get("content-desc") or ""):
        if not t:
            continue
        ok = (mode == "exact" and t == want) or (mode == "prefix" and t.startswith(want)) \
             or (mode == "regex" and re.search(want, t))
        if ok:
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                print((x1 + x2) // 2, (y1 + y2) // 2)
                sys.exit(0)
sys.exit(1)
PY
}

# find_switch <label>: the checkable node on the same row as the label text.
# Prints "x y checked" (checked = true|false).
find_switch() {
  python3 - "$OUT/ui-last.xml" "$1" <<'PY'
import re, sys, xml.etree.ElementTree as ET
path, label = sys.argv[1:3]
try:
    nodes = list(ET.parse(path).getroot().iter("node"))
except Exception:
    sys.exit(1)
def box(n):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
    return tuple(map(int, m.groups())) if m else None
lab = next((box(n) for n in nodes if (n.get("text") or "") == label and box(n)), None)
if not lab:
    sys.exit(1)
cy = (lab[1] + lab[3]) // 2
for n in nodes:
    b = box(n)
    if n.get("checkable") == "true" and b and b[1] <= cy <= b[3] and b[0] >= lab[0]:
        print((b[0] + b[2]) // 2, (b[1] + b[3]) // 2, n.get("checked"))
        sys.exit(0)
sys.exit(1)
PY
}

wait_for() { # wait_for <mode> <text> <timeout_s>: prints center when found
  local end=$((SECONDS + $3)) pos
  while [ $SECONDS -lt $end ]; do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    sleep 1
  done
  return 1
}

tap_text() { # tap_text <mode> <text> <timeout>
  local pos
  pos=$(wait_for "$1" "$2" "$3") || return 1
  adb shell input tap $pos
}

screen_box() { # prints "w h" of the current window from the last dump
  python3 - "$OUT/ui-last.xml" <<'PY'
import re, sys, xml.etree.ElementTree as ET
try:
    n = next(ET.parse(sys.argv[1]).getroot().iter("node"))
    x1, y1, x2, y2 = map(int, re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds")).groups())
    print(x2, y2)
except Exception:
    print(1280, 720)
PY
}

swipe() { # swipe up|down (content direction: up = scroll towards the end)
  local wh w h
  wh=$(screen_box); w=${wh% *}; h=${wh#* } # window size of the last dump; a dump here would cost seconds
  if [ "$1" = up ]; then adb shell input swipe $((w / 2)) $((h * 4 / 5)) $((w / 2)) $((h / 4)) 300
  else adb shell input swipe $((w / 2)) $((h / 4)) $((w / 2)) $((h * 4 / 5)) 300; fi
  sleep 1
}

# scroll_find <mode> <text> [max_swipes]: scroll the settings column until the text is on screen.
scroll_find() {
  local i pos
  for i in $(seq 0 "${3:-10}"); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    swipe up
  done
  return 1
}
scroll_top() { # quick flings in one adb call; landing exactly does not matter at the top
  local wh w h; wh=$(screen_box); w=${wh% *}; h=${wh#* }
  adb shell "for i in 1 2 3 4 5 6; do input swipe $((w / 2)) $((h / 4)) $((w / 2)) $((h * 4 / 5)) 100; sleep 0.3; done"
  sleep 1
}

screenshot() {
  SHOT=$((SHOT + 1))
  adb exec-out screencap -p > "$OUT/$(printf '%02d' $SHOT)-$1.png" 2>/dev/null || true
}

app_pid() { sh_adb pidof "$PKG"; }
service_running() { sh_adb dumpsys activity services "$PKG" | grep -q "MeasurementService"; }
crash_count() { adb logcat -d -b crash 2>/dev/null | tr -d '\r' | grep -c "Process: $PKG" || true; }

# wait_meter <timeout_s>: 0 when the meter is shown; denies first-launch permission prompts
# (same handling as adb-smoke.sh, #39).
wait_meter() {
  local end=$((SECONDS + $1)) pos
  while [ $SECONDS -lt $end ]; do
    if dump_ui; then
      # The home screen has a "設定" of its own (the system settings) until the app is in front.
      grep -q "package=\"$PKG\"" "$OUT/ui-last.xml" && find_node exact "設定" >/dev/null && return 0
      if pos=$(find_node regex "^Don.t allow$"); then
        adb shell input tap $pos
      elif grep -q 'package="com[.a-z]*android.permissioncontroller"' "$OUT/ui-last.xml"; then
        adb shell input keyevent KEYCODE_BACK
        sleep 1
      fi
    fi
    sleep 1
  done
  return 1
}

launch() { adb shell am start -W -n "$ACT" >/dev/null 2>&1; wait_meter "${1:-30}"; }

# open_page <label>: a page of the open settings (left menu). Fails on a version without pages.
open_page() { dump_ui; local pos; pos=$(find_node exact "$1") || return 1; adb shell input tap $pos; sleep 1; dump_ui; }

# start_logging / stop_logging: the button on the meter; the update baseline (before S6) has it only in the settings.
start_logging() {
  dump_ui
  if find_node exact "記録開始" >/dev/null; then tap_text exact "記録開始" 10 && wait_for exact "記録停止" 20 >/dev/null; return; fi
  tap_text exact "設定" 10 || return 1
  tap_text exact "記録開始" 10 || return 1
  wait_for exact "状態: 記録中" 20 >/dev/null || return 1
  tap_text prefix "← メーター" 10 >/dev/null || adb shell input keyevent KEYCODE_BACK
}
stop_logging() {
  dump_ui
  if find_node exact "記録停止" >/dev/null; then tap_text exact "記録停止" 10 && wait_for exact "記録開始" 20 >/dev/null; return; fi
  tap_text exact "設定" 10 || return 1
  tap_text exact "記録停止" 10 || return 1
  wait_for exact "状態: 停止" 20 >/dev/null || return 1
  tap_text prefix "← メーター" 10 >/dev/null || adb shell input keyevent KEYCODE_BACK
}

# step_scroll up|down: 40 % of the window at about 240 px/s, too slow to fling, so every row passes
# through the visible part.
step_scroll() {
  local wh w h a b
  wh=$(screen_box); w=${wh% *}; h=${wh#* }; a=$((h * 3 / 4)); b=$((h * 7 / 20))
  [ "$1" = up ] || { a=$b; b=$((h * 3 / 4)); }
  # Left of the middle: right of the settings menu, and on the left column of the details screen.
  adb shell input swipe $((w * 2 / 5)) $a $((w * 2 / 5)) $b $(((h * 2 / 5) * 1000 / 240))
  sleep 0.3
}
step_find() { # step_find <mode> <text> [max_steps]: from here down, small steps that cannot fling past a row
  local i pos
  for i in $(seq 0 "${3:-60}"); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    step_scroll up
  done
  return 1
}
# slow_find <mode> <text>: on the screen as it is, else the same from the top.
slow_find() {
  local pos
  if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
  scroll_top; step_find "$1" "$2"
}
tap_slow() { local pos; pos=$(slow_find "$1" "$2") || return 1; adb shell input tap $pos; sleep 1; }

# set_debug_mode true|false: the switch on the developer page of the open settings (demo input is offered only when ON).
set_debug_mode() {
  local pos
  open_page "詳細設定" || return 1
  pos=$(find_switch "デバッグモード") || return 1
  [ "${pos##* }" = "$1" ] && return 0
  adb shell input tap ${pos% *}; sleep 1
  dump_ui; pos=$(find_switch "デバッグモード") && [ "${pos##* }" = "$1" ]
}
# no_demo_check <step>: reads every normal page of the open settings to its end; without debug mode nothing
# synthetic may be offered. The developer page is left out: its switch explains the synthetic data.
no_demo_check() {
  local i page all="$OUT/$1-texts.txt" prev cur hits missing=
  : > "$all"
  for page in "計測と表示" "車両" "自動開始・AI" "送信と登録" "権限"; do
    open_page "$page" || { missing="$missing $page"; continue; }
    prev=
    for i in $(seq 1 30); do
      if dump_ui; then
        cur=$(grep -o 'text="[^"]*"' "$OUT/ui-last.xml" | grep -v '""')
        [ -n "$cur" ] && [ "$cur" = "$prev" ] && break
        echo "$cur" >> "$all"; prev=$cur
      fi
      step_scroll up
    done
  done
  hits=$(grep -E '合成|デモ|SYNTHETIC|MOCK' "$all" | sort -u | tr '\n' ' ')
  if [ -n "$missing" ] || ! grep -q '定義XMLを選択' "$all"; then record "$1" FAIL "settings not read to the end (missing:$missing): $(sort -u "$all" | tr '\n' ' ' | cut -c1-1200)"
  elif [ -n "$hits" ]; then record "$1" FAIL "demo input shown: $hits"
  else record "$1" PASS "debug mode OFF: nothing synthetic in the settings"; fi
}
