#!/usr/bin/env bash
set -euo pipefail

# Never use an attached personal device for this regression test.
serial=emulator-5554
adb_cmd=(adb -s "$serial")
[[ $("${adb_cmd[@]}" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
old_apk=${1:?previous signed APK required}
expected_version=${3:-$(grep -E '^VERSION_NAME=' NekoBox/nb4a.properties | head -n1 | cut -d= -f2- | tr -d '\r\n ')}
new_apk=${2:-NekoBox/app/build/outputs/apk/oss/release/NekoBox-${expected_version}-x86_64.apk}
pkg=moe.nb4a.siu
activity=$pkg/io.nekohasekai.sagernet.ui.MainActivity
marker=NekoPro-Upgrade-Smoke
proxy_address=127.0.0.1:1080
if [[ ${NEKO_SMOKE_TRAFFIC:-false} == true ]]; then
  proxy_address=10.0.2.2:18080
fi

export ADB_SERIAL=$serial

ui_dump() {
  local result
  result=$("${adb_cmd[@]}" shell uiautomator dump /data/local/tmp/neko-upgrade-window.xml)
  [[ "$result" == *"dumped to:"* ]] || return 1
  "${adb_cmd[@]}" exec-out cat /data/local/tmp/neko-upgrade-window.xml
}

wait_for_view() {
  local attr=$1 value=$2 xml result
  for ((attempt=0; attempt<12; attempt++)); do
    if xml=$(ui_dump) && result=$(python3 -c '
import sys, re, xml.etree.ElementTree as ET
for node in ET.fromstring(sys.stdin.read()).iter("node"):
    attribute, expected = sys.argv[1:]
    if attribute == "text-prefix":
        match = node.get("text", "").startswith(expected)
    else:
        match = node.get(attribute, "") == expected
    if match:
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.attrib["bounds"]))
        print((x1+x2)//2, (y1+y2)//2)
        break
else:
    sys.exit(1)
' "$attr" "$value" <<< "$xml"); then
      printf '%s\n' "$result"
      return 0
    fi
    sleep 1
  done
  echo "Timed out waiting for $attr=$value" >&2
  printf '%s\n' "${xml:-No UI hierarchy captured}" >&2
  "${adb_cmd[@]}" shell dumpsys activity services "$pkg" >&2 || true
  "${adb_cmd[@]}" exec-out tail -n 80 "/data/user/0/$pkg/cache/neko.log" 2>/dev/null >&2 || true
  return 1
}

"${adb_cmd[@]}" install -g "$old_apk"
version_code_from_package() {
  sed -n 's/^[[:space:]]*versionCode=\([0-9][0-9]*\)\([[:space:]].*\)\{0,1\}$/\1/p' | sed -n '1p'
}
old_code=$("${adb_cmd[@]}" shell dumpsys package "$pkg" | version_code_from_package)
[[ "$old_code" =~ ^[0-9]+$ ]]
# Let the baseline complete startup and initialize its profile store before sending
# the synthetic import. The upgrade gate is about persisted data on an installed app.
# Wait for the main FAB (present in both v1.2.2 and newer builds; "Add Profile" is
# inside the overflow menu on v1.2.2).
"${adb_cmd[@]}" shell am start -W -n "$activity"
wait_for_view resource-id "$pkg:id/fab" >/dev/null
"${adb_cmd[@]}" shell am start -W -n "$activity" -a android.intent.action.VIEW -d "socks://$proxy_address#$marker"
wait_for_view text 'Import profile' >/dev/null
read -r x y <<< "$(wait_for_view resource-id android:id/button1)"
"${adb_cmd[@]}" shell input tap "$x" "$y"
wait_for_view text "$marker" >/dev/null

# Keep the same application data directory: never uninstall or use pm clear.
"${adb_cmd[@]}" shell am force-stop "$pkg"
"${adb_cmd[@]}" install -r -g "$new_apk"
package_info=$("${adb_cmd[@]}" shell dumpsys package "$pkg")
new_code=$(version_code_from_package <<< "$package_info")
if [[ ! "$new_code" =~ ^[0-9]+$ ]] || (( new_code <= old_code )); then
  printf 'Expected a higher versionCode after upgrade: before=%s after=%s\n' "$old_code" "$new_code" >&2
  exit 1
fi
if ! grep -Fxq "versionName=$expected_version" <<< "$(sed -n 's/^ *\(versionName=.*\)$/\1/p' <<< "$package_info")"; then
  echo "Installed version is not ${expected_version}." >&2
  exit 1
fi
"${adb_cmd[@]}" shell am start -W -n "$activity"
wait_for_view text "$marker" >/dev/null
printf 'Signed %s -> %s in-place upgrade preserved the imported test profile.\n' "$(basename "$old_apk")" "$expected_version"

if [[ ${NEKO_SMOKE_TRAFFIC:-false} != true ]]; then
  exit 0
fi

tap_view() {
  local coordinates x y
  coordinates=$(wait_for_view "$@")
  read -r x y <<< "$coordinates"
  "${adb_cmd[@]}" shell input tap "$x" "$y"
}

# Seed settings and a private fixture CA only on the disposable emulator. The profile
# database and application ID remain those that survived the signed in-place upgrade.
"${adb_cmd[@]}" shell am force-stop "$pkg"
"${adb_cmd[@]}" root
"${adb_cmd[@]}" wait-for-device
test "$("${adb_cmd[@]}" shell id -u | tr -d '\r')" = 0
smoke_dir=$(mktemp -d)
fixture_pid=
cleanup() {
  if [[ -n "$fixture_pid" ]]; then
    kill "$fixture_pid" 2>/dev/null || true
    cat "$smoke_dir/fixture.log"
  fi
  rm -rf -- "$smoke_dir"
}
trap cleanup EXIT
db_path="/data/user/0/$pkg/databases/configuration.db"
ca_path="/data/user/0/$pkg/files/ca.pem"
"${adb_cmd[@]}" pull "$db_path" "$smoke_dir/configuration.db"
"${adb_cmd[@]}" pull "${db_path}-wal" "$smoke_dir/configuration.db-wal" >/dev/null 2>&1 || true
rm -f "$smoke_dir/configuration.db-shm"
python3 - "$smoke_dir/configuration.db" <<'PYTHON'
import sqlite3
import sys

db = sqlite3.connect(sys.argv[1])
try:
    with db:
        db.execute("PRAGMA journal_mode=DELETE;")
        db.executemany(
            "INSERT OR REPLACE INTO KeyValuePair (key, valueType, value) VALUES (?, 5, ?)",
            [
                ("connectionTestURL", b"https://neko-smoke.test:18443/check"),
                # Keep the UI idle for Android's accessibility dump while the VPN is active.
                ("speedInterval", b"0"),
                ("speedTestMode", b"simple_download"),
                ("simpleDownloadURL", b"https://neko-smoke.test:18443/download"),
            ],
        )
finally:
    db.close()
PYTHON
openssl req -x509 -newkey rsa:2048 -noenc -days 1 -subj '/CN=neko-smoke.test' \
  -addext 'subjectAltName=DNS:neko-smoke.test' -keyout "$smoke_dir/key.pem" -out "$smoke_dir/cert.pem" 2>/dev/null
"${adb_cmd[@]}" push "$smoke_dir/configuration.db" /data/local/tmp/neko-smoke-config.db
"${adb_cmd[@]}" push "$smoke_dir/cert.pem" /data/local/tmp/neko-smoke-ca.pem
"${adb_cmd[@]}" shell "set -e; rm -f '${db_path}-wal' '${db_path}-shm'; cat /data/local/tmp/neko-smoke-config.db > '$db_path'; cat /data/local/tmp/neko-smoke-ca.pem > '$ca_path'; chown \$(stat -c %u:%g '$db_path') '$ca_path'; restorecon '$ca_path'; rm /data/local/tmp/neko-smoke-config.db /data/local/tmp/neko-smoke-ca.pem"

python3 .github/scripts/android-smoke-fixture.py "$smoke_dir/cert.pem" "$smoke_dir/key.pem" > "$smoke_dir/fixture.log" 2>&1 &
fixture_pid=$!
for ((attempt=0; attempt<20; attempt++)); do
  if grep -Fq 'fixture ready' "$smoke_dir/fixture.log"; then break; fi
  kill -0 "$fixture_pid"
  sleep 0.25
done
grep -Fq 'fixture ready' "$smoke_dir/fixture.log"
"${adb_cmd[@]}" shell cmd appops set "$pkg" ACTIVATE_VPN allow
"${adb_cmd[@]}" shell am start -W -n "$activity"
tap_view text "$marker"
tap_view resource-id "$pkg:id/fab"
wait_for_view text 'Connected, tap to check connection' >/dev/null
tap_view text 'Connected, tap to check connection'
wait_for_view text-prefix 'Success: HTTPS handshake took ' >/dev/null
tap_view resource-id "$pkg:id/profile_speed_test"
wait_for_view text-prefix '↓ ' >/dev/null
grep -Fq 'SOCKS CONNECT neko-smoke.test:18443' "$smoke_dir/fixture.log"
grep -Fq '"GET /check HTTP/1.1" 204' "$smoke_dir/fixture.log"
grep -Fq 'served test download' "$smoke_dir/fixture.log"
grep -Fq '"HEAD /download HTTP/1.1" 200' "$smoke_dir/fixture.log"
printf 'The upgraded app reached the named HTTPS fixture through SOCKS and recorded a download rate.\n'

profile_count() {
  local profile_db="$smoke_dir/profiles.db"
  local sager_db="/data/user/0/$pkg/databases/sager_net.db"
  rm -f "$profile_db" "${profile_db}-wal" "${profile_db}-shm"
  "${adb_cmd[@]}" pull "$sager_db" "$profile_db" >/dev/null
  "${adb_cmd[@]}" pull "${sager_db}-wal" "${profile_db}-wal" >/dev/null 2>&1 || true
  python3 - "$profile_db" <<'PYTHON'
import sqlite3
import sys

db = sqlite3.connect(sys.argv[1])
try:
    print(db.execute("SELECT count(*) FROM proxy_entities").fetchone()[0])
finally:
    db.close()
PYTHON
}

# Copy the synthetic node through the existing export menu. Returning to the
# foreground must leave the database alone until the import item is tapped.
tap_view resource-id "$pkg:id/fab"
wait_for_view content-desc 'Connect' >/dev/null
test "$(profile_count)" = 1
tap_view resource-id "$pkg:id/share"
tap_view text 'Export to Clipboard'
tap_view text 'Standard'
wait_for_view text 'Successfully export!' >/dev/null
"${adb_cmd[@]}" shell input keyevent KEYCODE_HOME
"${adb_cmd[@]}" shell am start -W -n "$activity"
wait_for_view text "$marker" >/dev/null
test "$(profile_count)" = 1
tap_view resource-id "$pkg:id/action_add"
tap_view text 'Import from Clipboard'
wait_for_view text 'Added' >/dev/null
test "$(profile_count)" = 2
printf 'Clipboard contents survived a resume without import and were imported only after the menu tap.\n'
