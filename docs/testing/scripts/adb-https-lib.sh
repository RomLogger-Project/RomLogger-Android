# shellcheck shell=bash
# S7/S11: helpers for emulator tests that pair the app with an HTTPS server on this host (sourced after
# adb-ui-lib.sh). Requires: WORK (private temp dir), OUT, abort().

# The app trusts system CAs only: puts a throwaway CA into the emulator's system store (needs `adb root`:
# google_apis image, API 33 or lower) and issues $WORK/srv.pem + srv.key for 10.0.2.2 / 127.0.0.1.
install_throwaway_ca() {
  local ca
  adb root >/dev/null 2>&1; sleep 3; adb wait-for-device
  [ "$(sh_adb id -u)" = 0 ] || abort root "adb root unavailable (needs a google_apis image)"
  openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=RomLogger CI throwaway CA" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -keyout "$WORK/ca.key" -out "$WORK/ca.pem" 2>/dev/null
  openssl req -newkey rsa:2048 -nodes -subj "/CN=10.0.2.2" -keyout "$WORK/srv.key" -out "$WORK/srv.csr" 2>/dev/null
  printf 'subjectAltName=IP:10.0.2.2,IP:127.0.0.1\nbasicConstraints=CA:FALSE\nauthorityKeyIdentifier=keyid\n' > "$WORK/srv.ext"
  openssl x509 -req -days 2 -in "$WORK/srv.csr" -CA "$WORK/ca.pem" -CAkey "$WORK/ca.key" -CAcreateserial \
    -extfile "$WORK/srv.ext" -out "$WORK/srv.pem" 2>/dev/null || abort server "could not create the synthetic certificate"
  ca=$(openssl x509 -subject_hash_old -noout -in "$WORK/ca.pem").0
  adb push "$WORK/ca.pem" "/data/local/tmp/$ca" >/dev/null 2>&1
  adb shell "set -e; S=/system/etc/security/cacerts; T=/data/local/tmp/cacerts; rm -rf \$T; cp -r \$S \$T; mv /data/local/tmp/$ca \$T/
    mount -t tmpfs tmpfs \$S; cp \$T/* \$S/; chmod 755 \$S; chmod 644 \$S/*; chcon u:object_r:system_file:s0 \$S \$S/*; rm -rf \$T" > "$OUT/ca-install.txt" 2>&1
  sh_adb ls /system/etc/security/cacerts | grep -q "^$ca" || abort system_ca "throwaway CA not in the system store: $(tail -1 "$OUT/ca-install.txt")"
}

slow_find() { # slow_find <mode> <text>: from the top, small steps that cannot fling past a row
  local i pos wh w h
  scroll_top
  for i in $(seq 0 60); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    wh=$(screen_box); w=${wh% *}; h=${wh#* }
    adb shell input swipe $((w / 2)) $((h * 3 / 4)) $((w / 2)) $((h / 2)) 900
    sleep 1
  done
  return 1
}
# The on-screen keyboard is not in the uiautomator dump, so taps on fields behind it would type keys.
# Android re-enables a default keyboard when all are disabled, so close it after each entry instead.
hide_keyboard() {
  local i
  for i in 1 2 3 4 5; do
    sh_adb dumpsys input_method | grep -q "mInputShown=true" || return 0
    adb shell input keyevent KEYCODE_BACK; sleep 1
  done
  return 1
}
type_text() { sleep 1; adb shell input text "$1"; sleep 1; hide_keyboard; }
tap_slow() { local pos; pos=$(slow_find "$1" "$2") || return 1; adb shell input tap $pos; sleep 1; }
