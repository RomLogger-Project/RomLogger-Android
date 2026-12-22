# shellcheck shell=bash
# S12-D: display delivery v1 on the emulator (sourced by adb-release-update.sh, which has the
# registered release build, the synthetic HTTPS server and the UI helpers). Synthetic values only.
# The emulator has measured IMU values and no measured speed, so the standstill is never proven: a
# layout must stay held until it is chosen on the device. The automatic switch after a proven
# standstill is covered by RemoteDisplayPresetReceiverTest.

display_put() { # display_put <version> <name> <ttl_s> [after_plan]; returns once the app has been offered it
  local before i; before=$(server_get display_id)
  python3 - "$WORK/display.json" "$@" <<'PY'
import json, os, sys
path, version, name, ttl = sys.argv[1], int(sys.argv[2]), sys.argv[3], int(sys.argv[4])
w = lambda i, l, u, lo, hi: dict(parameterId=i, label=l, unit=u, style="DIGITAL", min=lo, max=hi, decimals=0, staleAfterMs=2000)
spec = {"ttl_s": ttl, "after_plan": sys.argv[5] if len(sys.argv) > 5 else None, "preset": {
    "schemaVersion": 1, "presetId": "custom", "version": version, "name": name,
    "widgets": [w("ecu.engine_speed", name + "RPM", "rpm", 0, 8000), w("ecu.maf", name + "MAF", "g/s", 0, 300)]}}
if name == "BAD":
    spec["preset"]["widgets"][0]["imageUrl"] = "https://example.invalid/a.png"
open(path + ".tmp", "w").write(json.dumps(spec)); os.replace(path + ".tmp", path)
PY
  # The server gives the request its ID at the next claim; until then display_wait would read the previous one.
  for i in $(seq 1 60); do [ "$(server_get display_id)" != "$before" ] && return 0; sleep 0.5; done
  return 1
}
# display_wait <state> <timeout_s>: prints "state reason shown" of the current request's report.
display_wait() {
  local end=$((SECONDS + $2)) r=
  while [ $SECONDS -lt $end ]; do
    r=$(python3 - "$WORK/server.json" "$1" <<'PY'
import json, sys
s = json.load(open(sys.argv[1]))
print(next((f"{r['state']} {r['reason']} {r['shown']}" for r in s["display_reports"] if r["id"] == s["display_id"] and r["state"] == sys.argv[2]), ""))
PY
)
    [ -n "$r" ] && { echo "$r"; return 0; }
    sleep 1
  done
  echo "no $1 report"; return 1
}
display_meter_has() { dump_ui && find_node exact "$1" >/dev/null && echo shown || echo missing; }
display_choose() { # opens the settings and taps the "show it, parked" button
  open_settings && tap_slow exact "停車中なので反映する" && scroll_top && to_meter
}
display_shape() { python3 -c 'import json,sys; s=json.load(open(sys.argv[1])); print(len(s["segments"]), len(s["profiles"]))' "$WORK/server.json"; }

display_delivery_checks() {
  local pos before v
  launch 40 || { record display_setup FAIL "meter not shown"; return; }
  # Permission OFF (default): nothing is asked, even while recording.
  tap_text exact "記録開始" 10; wait_for exact "記録停止" 25 >/dev/null || { record display_setup FAIL "run did not start"; return; }
  sleep 8
  check display_default_off 0 "$(server_get display_claims)" "display claims without the owner's permission"
  open_settings
  slow_find exact "遠隔からの計測・表示の変更を許可" >/dev/null || { record display_setup FAIL "permission row not found"; return; }
  pos=$(find_switch "遠隔からの計測・表示の変更を許可") || { record display_setup FAIL "permission switch not found"; return; }
  adb shell input tap ${pos% *}; sleep 1
  scroll_top; to_meter
  sleep 8; before=$(display_shape)

  # 1. Display-only change: held, then chosen on the device.
  display_put 1 AAA 3600
  v=$(display_wait held 30); check display_held "held stop_state_unknown standard/1" "$v" "held while the standstill is not proven"
  check display_old_kept missing "$(display_meter_has AAARPM)" "old layout while held"
  wait_for prefix "表示変更を保留中" 10 >/dev/null && v=shown || v=missing
  check display_held_chip shown "$v" "held chip on the meter"; screenshot display-held
  display_choose
  v=$(display_wait applied 20); check display_applied "applied None custom/1" "$v" "applied by the owner's choice"
  check display_new_shown shown "$(display_meter_has AAARPM)" "new layout on the meter"
  check display_missing_value shown "$(display_meter_has 未取得)" "an item that is not measured shows 未取得, never 0"
  screenshot display-applied
  sleep 6
  check display_measurement_untouched "$before" "$(display_shape)" "run/segments and profile revisions seen by the server"

  # 2. Invalid content, a plan that is not applied, and expiry while held: the layout stays.
  display_put 2 BAD 3600; v=$(display_wait rejected 30)
  check display_invalid "rejected display_preset_invalid custom/1" "$v" "unknown key (external URL) refused"
  display_put 2 LNK 3600 00000000-0000-4000-8000-00000000a009; v=$(display_wait rejected 30)
  check display_linked "rejected linked_plan_not_applied custom/1" "$v" "linked measurement change not applied"
  display_put 2 EXP 15; display_wait held 14 >/dev/null; v=$(display_wait expired 40)
  check display_expired "expired expired_while_held custom/1" "$v" "expired while held"
  check display_still_old shown "$(display_meter_has AAARPM)" "layout kept after three refusals"

  # 3. The result survives a server failure and a process restart, and so does the layout.
  echo hold > "$WORK/display_reports"
  display_put 3 CCC 3600; sleep 12
  display_choose; sleep 3
  adb shell am force-stop $PKG; sleep 2
  launch 40 || record display_restart FAIL "meter not shown after restart"
  check display_restart shown "$(display_meter_has CCCRPM)" "received layout after a process restart"
  screenshot display-after-restart
  [ "$(server_get display_held_reports)" -gt 0 ] && record display_report_refused PASS "reports refused with 503: $(server_get display_held_reports)" || record display_report_refused FAIL "no report was attempted"
  rm -f "$WORK/display_reports"
  tap_text exact "記録開始" 10; wait_for exact "記録停止" 25 >/dev/null
  v=$(display_wait applied 90); check display_result_resent "applied None custom/3" "$v" "result sent after the restart"
  tap_text exact "記録停止" 10; wait_for exact "記録開始" 20 >/dev/null
  adb shell am force-stop $PKG; sleep 1
}
