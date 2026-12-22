#!/usr/bin/env bash
# S4-B B2: APK-level separation checks between the fieldTest candidate and the standard APKs.
# Reads the three APKs built from the same commit in the same job (no device, no network).
#
# Usage: check-field-apk.sh <field.apk> <debug.apk> <release.apk> <out_dir>
#   ANDROID_HOME   SDK with build-tools (aapt2, dexdump)
#   FIELD_STAGE    pre-b1 | integrated (from check-field-gate.sh; default integrated = strict)
#   EXPECT_SOURCE_SHA  commit expected in BuildConfig.SOURCE_SHA (INFO only)
#
# Checks (FAIL = exit 1; "PENDING_B1" = not yet applicable before the B1 merge, never in
# integrated stage):
#   standard debug + release
#     - no class under io/github/zawa356/romlogger/field/ in any classes*.dex
#     - manifest has no FieldTestActivity; package is not *.fieldtest; versionName not *-fieldtest
#   field
#     - package io.github.zawa356.romlogger.fieldtest, versionName ends with -fieldtest
#     - no OpenPortProbeActivity (manifest or dex)
#     - (integrated) field classes present incl. FieldTestActivity; the only launcher activity is
#       io.github.zawa356.romlogger.field.FieldTestActivity; no USB_DEVICE_ATTACHED intent-filter
#       anywhere (MainActivity included) = no USB auto-start / default-app prompt
# Writes <out_dir>/field-apk-check.tsv (check, PASS|FAIL|PENDING_B1|INFO, detail) and .md.
set -u
FIELD=${1:?field apk}
DEBUG=${2:?debug apk}
RELEASE=${3:?release apk}
OUT=${4:?out dir}
STAGE=${FIELD_STAGE:-integrated}
mkdir -p "$OUT"
TSV="$OUT/field-apk-check.tsv"
MD="$OUT/field-apk-check.md"
: > "$TSV"
BT=$(ls -d "${ANDROID_HOME:?ANDROID_HOME not set}"/build-tools/*/ | sort -V | tail -1)
AAPT2="${BT}aapt2"
DEXDUMP="${BT}dexdump"
FIELD_PKG=io.github.zawa356.romlogger.fieldtest
FIELD_ACT=io.github.zawa356.romlogger.field.FieldTestActivity
rc=0
rec() { printf '%s\t%s\t%s\n' "$1" "$2" "${3:-}" >> "$TSV"; [ "$2" = FAIL ] && rc=1; return 0; }
# pending <check> <detail>: FAIL in integrated stage, PENDING_B1 before the B1 merge.
pending() { if [ "$STAGE" = integrated ]; then rec "$1" FAIL "$2"; else rec "$1" PENDING_B1 "$2"; fi; }

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
classes() { # <apk> -> class descriptors (one per line) of every classes*.dex
  local d; d="$TMP/$(basename "$1").d"
  mkdir -p "$d"
  unzip -o -q "$1" 'classes*.dex' -d "$d" 2>/dev/null || return 0
  for x in "$d"/classes*.dex; do
    [ -f "$x" ] && "$DEXDUMP" "$x" 2>/dev/null | sed -n "s/^ *Class descriptor *: *'\(.*\)'$/\1/p"
  done
}
dexbytes_have() { # <apk> <string>: 0 when any dex string table contains it
  local d; d="$TMP/$(basename "$1").d"
  grep -aqF "$2" "$d"/classes*.dex 2>/dev/null
}
badging() { "$AAPT2" dump badging "$1" 2>/dev/null; }
manifest() { "$AAPT2" dump xmltree --file AndroidManifest.xml "$1" 2>/dev/null; }
pkg_of() { echo "$1" | sed -n "s/^package: name='\([^']*\)'.*/\1/p"; }
vname_of() { echo "$1" | sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p"; }

# --- standard APKs -----------------------------------------------------------
for v in debug release; do
  apk=$DEBUG; [ $v = release ] && apk=$RELEASE
  if [ ! -f "$apk" ]; then rec "${v}_apk" FAIL "missing: $apk"; continue; fi
  b=$(badging "$apk"); m=$(manifest "$apk")
  cls=$(classes "$apk")
  n_all=$(echo "$cls" | sed '/^$/d' | wc -l)
  n_field=$(echo "$cls" | grep -c '^Lio/github/zawa356/romlogger/field/' || true)
  n_core_field=$(echo "$cls" | grep -c '^Lio/github/zawa356/romlogger/core/vehicle/field/' || true)
  if [ "$n_all" -eq 0 ]; then rec "${v}_dex_readable" FAIL "no classes read by dexdump"
  elif [ "$n_field" -eq 0 ]; then rec "${v}_no_field_classes" PASS "0 of $n_all classes under io/github/zawa356/romlogger/field/"
  else rec "${v}_no_field_classes" FAIL "$n_field field classes: $(echo "$cls" | grep '^Lio/github/zawa356/romlogger/field/' | head -5 | tr '\n' ' ')"; fi
  rec "${v}_core_field_classes" INFO "$n_core_field core/vehicle/field classes (core library, reachable only from app/src/fieldTest and app/src/product)"
  if echo "$m" | grep -q 'FieldTestActivity'; then rec "${v}_no_field_activity" FAIL "manifest declares FieldTestActivity"
  else rec "${v}_no_field_activity" PASS "manifest has no FieldTestActivity"; fi
  p=$(pkg_of "$b"); vn=$(vname_of "$b")
  case "$p" in *.fieldtest) rec "${v}_package" FAIL "$p";; "") rec "${v}_package" FAIL "unreadable";; *) rec "${v}_package" PASS "$p";; esac
  case "$vn" in *-fieldtest) rec "${v}_version_name" FAIL "$vn";; *) rec "${v}_version_name" PASS "$vn";; esac
done

# --- field APK ---------------------------------------------------------------
if [ ! -f "$FIELD" ]; then
  rec field_apk FAIL "missing: $FIELD"
else
  b=$(badging "$FIELD"); m=$(manifest "$FIELD")
  cls=$(classes "$FIELD")
  p=$(pkg_of "$b"); vn=$(vname_of "$b")
  [ "$p" = "$FIELD_PKG" ] && rec field_package PASS "$p" || rec field_package FAIL "expected $FIELD_PKG, got ${p:-unreadable}"
  case "$vn" in *-fieldtest) rec field_version_name PASS "$vn";; *) rec field_version_name FAIL "expected *-fieldtest, got ${vn:-unreadable}";; esac
  if echo "$m" | grep -q 'OpenPortProbeActivity' || echo "$cls" | grep -q 'OpenPortProbeActivity;$'; then
    rec field_no_probe FAIL "OpenPortProbeActivity present (debug-only bench probe)"
  else rec field_no_probe PASS "no OpenPortProbeActivity in manifest or dex"; fi
  n_field=$(echo "$cls" | grep -c '^Lio/github/zawa356/romlogger/field/' || true)
  if echo "$cls" | grep -qx 'Lio/github/zawa356/romlogger/field/FieldTestActivity;'; then
    rec field_classes PASS "$n_field classes under io/github/zawa356/romlogger/field/ incl. FieldTestActivity"
  else pending field_classes "FieldTestActivity not in dex ($n_field field classes)"; fi
  launchers=$(echo "$b" | sed -n "s/^launchable-activity: name='\([^']*\)'.*/\1/p" | sort -u)
  if [ "$launchers" = "$FIELD_ACT" ]; then rec field_launcher PASS "only launcher: $FIELD_ACT"
  else pending field_launcher "launcher activities: $(echo "${launchers:-none}" | tr '\n' ' ') (expected only $FIELD_ACT)"; fi
  if echo "$m" | grep -q 'USB_DEVICE_ATTACHED'; then
    pending field_no_usb_attach "USB_DEVICE_ATTACHED intent-filter present (USB auto-start / default-app prompt)"
  else rec field_no_usb_attach PASS "no USB_DEVICE_ATTACHED intent-filter (no USB auto-start)"; fi
  exported=$(echo "$m" | awk '
    function flush() { if (kind != "" && isexp == 1) print kind ":" name; kind=""; name=""; isexp=0 }
    /^ *E: / { flush(); if ($2 ~ /^(activity|activity-alias|service|receiver|provider)$/) kind=$2; next }
    kind != "" && /:name\(0x01010003\)=/ { n=$0; sub(/^[^=]*="/,"",n); sub(/".*$/,"",n); name=n }
    kind != "" && /:exported\(0x01010010\)=/ { if ($0 ~ /=(true|0xffffffff)/) isexp=1 }
    END { flush() }')
  rec field_exported_components INFO "$(echo "${exported:-none}" | tr '\n' ' ')"
  # Review P2-1: only the field launcher may be exported (MainActivity must not be startable from outside).
  extra=$(echo "$exported" | grep -v '^$' | grep -vE ":${FIELD_ACT//./\\.}\$|:androidx\\." || true)
  if [ -n "$extra" ]; then pending field_only_launcher_exported "unexpected exported: $(echo "$extra" | tr '\n' ' ')"
  else rec field_only_launcher_exported PASS "only FieldTestActivity (+androidx library components)"; fi
  if [ -n "${EXPECT_SOURCE_SHA:-}" ]; then
    if dexbytes_have "$FIELD" "$EXPECT_SOURCE_SHA"; then rec field_source_sha INFO "BuildConfig.SOURCE_SHA contains $EXPECT_SOURCE_SHA"
    else rec field_source_sha INFO "BuildConfig.SOURCE_SHA != $EXPECT_SOURCE_SHA (gradle reads GITHUB_SHA; on pull_request that is the merge commit)"; fi
  fi
fi

{
  echo "## Field APK separation checks (stage: $STAGE)"
  echo
  echo "| check | result | detail |"
  echo "|---|---|---|"
  awk -F'\t' '{gsub(/\|/,"/",$3); printf "| %s | %s | %s |\n", $1, $2, $3}' "$TSV"
  echo
  if [ $rc -eq 0 ]; then echo "Separation: **PASS**"; else echo "Separation: **FAIL**"; fi
  grep -q $'\tPENDING_B1\t' "$TSV" && echo "PENDING_B1 = B1（FieldTestActivity / field manifest）未統合のため未適用。統合後は FAIL 扱い。"
} > "$MD"
cat "$MD"
exit $rc
