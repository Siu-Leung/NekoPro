#!/usr/bin/env bash
set -euo pipefail

# Empirical Android 7.0 (API 24, inside API 21-25) runtime gate on the signed release APK.
# Exercises all API 21 atomic file paths (`SubscriptionConfigStore`, `InstallSecretStore`, `ca.pem`),
# Clash subscription import, Selector fast-switching (`A -> B -> A`), VPN startup, and SOCKS HTTPS traffic.
serial=emulator-5554
adb_cmd=(adb -s "$serial")
[[ $("${adb_cmd[@]}" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
sdk_ver=$("${adb_cmd[@]}" shell getprop ro.build.version.sdk | tr -d '\r\n ')
if [[ "$sdk_ver" != "24" ]]; then
  echo "Expected Android 7.0 (API 24) emulator, got API $sdk_ver" >&2
  exit 1
fi

expected_version=${2:-$(grep -E '^VERSION_NAME=' NekoBox/nb4a.properties | head -n1 | cut -d= -f2- | tr -d '\r\n ')}
new_apk=${1:-NekoBox/app/build/outputs/apk/oss/release/NekoBox-${expected_version}-x86_64.apk}
pkg=moe.nb4a.siu
activity=$pkg/io.nekohasekai.sagernet.ui.MainActivity

export ADB_SERIAL=$serial

smoke_dir=$(mktemp -d)
fixture_pid=
cleanup() {
  if [[ -n "$fixture_pid" ]]; then
    kill "$fixture_pid" 2>/dev/null || true
    cat "$smoke_dir/fixture.log" || true
  fi
  rm -rf -- "$smoke_dir"
}
trap cleanup EXIT

ui_dump() {
  local result xml_file="$smoke_dir/window.xml"
  rm -f "$xml_file"
  result=$("${adb_cmd[@]}" shell uiautomator dump /data/local/tmp/neko-api24-window.xml | tr -d '\r')
  [[ "$result" == *"dumped to:"* ]] || return 1
  "${adb_cmd[@]}" pull /data/local/tmp/neko-api24-window.xml "$xml_file" >/dev/null 2>&1 || return 1
  cat "$xml_file"
}

find_view_coords() {
  local attr=$1 value=$2 xml=$3
  python3 -c '
import sys, re, xml.etree.ElementTree as ET
attribute, expected = sys.argv[1:]
for node in ET.fromstring(sys.stdin.read()).iter("node"):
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
' "$attr" "$value" <<< "$xml"
}

wait_for_view() {
  local attr=$1 value=$2 xml result
  for ((attempt=0; attempt<18; attempt++)); do
    if xml=$(ui_dump) && result=$(find_view_coords "$attr" "$value" "$xml"); then
      printf '%s\n' "$result"
      return 0
    fi
    sleep 1
  done
  echo "Timed out waiting for $attr=$value on API 24" >&2
  printf '%s\n' "${xml:-No UI hierarchy captured}" >&2
  "${adb_cmd[@]}" shell dumpsys activity services "$pkg" >&2 || true
  "${adb_cmd[@]}" shell tail -n 100 "/data/data/$pkg/cache/neko.log" 2>/dev/null >&2 || true
  "${adb_cmd[@]}" logcat -d -t 120 >&2 || true
  return 1
}

tap_view() {
  local coordinates x y
  coordinates=$(wait_for_view "$@")
  read -r x y <<< "$coordinates"
  "${adb_cmd[@]}" shell input tap "$x" "$y"
}

# 1. Install signed APK on Android 7.0 (API 24) and let initial DB/directories initialize.
"${adb_cmd[@]}" install -r -g "$new_apk"
package_info=$("${adb_cmd[@]}" shell dumpsys package "$pkg" | tr -d '\r')
if ! grep -Fxq "versionName=$expected_version" <<< "$(sed -n 's/^ *\(versionName=.*\)$/\1/p' <<< "$package_info")"; then
  echo "Installed version on API 24 is not ${expected_version}." >&2
  exit 1
fi
"${adb_cmd[@]}" shell am start -W -n "$activity"
wait_for_view resource-id "$pkg:id/fab" >/dev/null

# 2. Seed Clash API = enabled (forces InstallSecretStore atomic write on VPN start), test URLs, and fixture CA.
"${adb_cmd[@]}" shell am force-stop "$pkg"
"${adb_cmd[@]}" root
"${adb_cmd[@]}" wait-for-device
test "$("${adb_cmd[@]}" shell id -u | tr -d '\r')" = 0

data_dir="/data/data/$pkg"
db_path="$data_dir/databases/configuration.db"
sager_db_path="$data_dir/databases/sager_net.db"
ca_path="$data_dir/files/ca.pem"

"${adb_cmd[@]}" pull "$db_path" "$smoke_dir/configuration.db"
"${adb_cmd[@]}" pull "${db_path}-wal" "$smoke_dir/configuration.db-wal" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "${db_path}-shm" "$smoke_dir/configuration.db-shm" >/dev/null 2>&1 || true

python3 - "$smoke_dir/configuration.db" <<'PYTHON'
import sqlite3
import sys

with sqlite3.connect(sys.argv[1]) as db:
    db.execute("PRAGMA journal_mode=DELETE;")
    db.executemany(
        "INSERT OR REPLACE INTO KeyValuePair (key, valueType, value) VALUES (?, ?, ?)",
        [
            ("enableClashAPI", 1, b"\x01"),
            ("connectionTestURL", 5, b"https://neko-smoke.test:18443/check"),
            ("speedInterval", 5, b"0"),
            ("speedTestMode", 5, b"simple_download"),
            ("simpleDownloadURL", 5, b"https://neko-smoke.test:18443/download"),
        ],
    )
PYTHON

openssl req -x509 -newkey rsa:2048 -noenc -days 1 -subj '/CN=neko-smoke.test' \
  -addext 'subjectAltName=DNS:neko-smoke.test,IP:10.0.2.2' \
  -keyout "$smoke_dir/key.pem" -out "$smoke_dir/cert.pem" 2>/dev/null

"${adb_cmd[@]}" push "$smoke_dir/configuration.db" /data/local/tmp/neko-api24-config.db
"${adb_cmd[@]}" push "$smoke_dir/cert.pem" /data/local/tmp/neko-api24-ca.pem
"${adb_cmd[@]}" shell "set -e
  uid_gid=\$(stat -c '%u:%g' '$db_path' 2>/dev/null || ls -ln '$db_path' | awk '{print \$3\":\"\$4}')
  rm -f '${db_path}-wal' '${db_path}-shm'
  cat /data/local/tmp/neko-api24-config.db > '$db_path'
  mkdir -p '$data_dir/files'
  cat /data/local/tmp/neko-api24-ca.pem > '$ca_path'
  chown \"\$uid_gid\" '$db_path' '$ca_path'
  chmod 600 '$ca_path'
  restorecon '$db_path' '$ca_path' 2>/dev/null || true
  rm -f /data/local/tmp/neko-api24-config.db /data/local/tmp/neko-api24-ca.pem"

# 3. Start local HTTPS + SOCKS5 + /sub.yaml fixture on host.
python3 .github/scripts/android-smoke-fixture.py "$smoke_dir/cert.pem" "$smoke_dir/key.pem" > "$smoke_dir/fixture.log" 2>&1 &
fixture_pid=$!
for ((attempt=0; attempt<20; attempt++)); do
  if grep -Fq 'fixture ready' "$smoke_dir/fixture.log"; then break; fi
  kill -0 "$fixture_pid"
  sleep 0.25
done
grep -Fq 'fixture ready' "$smoke_dir/fixture.log"

"${adb_cmd[@]}" shell "appops set '$pkg' ACTIVATE_VPN allow 2>/dev/null || cmd appops set '$pkg' ACTIVATE_VPN allow 2>/dev/null || true"

# 4. Import HTTPS Clash YAML subscription on API 24 -> exercises SubscriptionConfigStore (atomicReplaceFile / Os.rename).
"${adb_cmd[@]}" shell am start -W -n "$activity" -a android.intent.action.VIEW \
  -d 'clash://install-config?url=https%3A%2F%2F10.0.2.2%3A18443%2Fsub.yaml&name=API24Sub'
wait_for_view text 'Import subscription' >/dev/null
tap_view resource-id android:id/button1

sub_written=false
for ((attempt=0; attempt<25; attempt++)); do
  if grep -Fq 'served test subscription' "$smoke_dir/fixture.log" &&
     "${adb_cmd[@]}" shell "ls '$data_dir/no_backup/subscription_configs'/group_*.conf '$data_dir/no_backup/subscription_configs'/group_*.meta >/dev/null 2>&1"; then
    sub_written=true
    break
  fi
  sleep 1
done
if [[ "$sub_written" != "true" ]]; then
  echo "SubscriptionConfigStore atomic file write failed or timed out on API 24." >&2
  "${adb_cmd[@]}" shell ls -la "$data_dir/no_backup" "$data_dir/no_backup/subscription_configs" >&2 || true
  "${adb_cmd[@]}" logcat -d -t 120 >&2 || true
  exit 1
fi
"${adb_cmd[@]}" shell "grep -Fq 'API24-Node-A' '$data_dir/no_backup/subscription_configs'/group_*.conf"
printf 'Verified SubscriptionConfigStore Os.rename atomic snapshot write on Android 7.0 (API 24).\n'

# 5. Enable Selector mode on API24Sub so A -> B -> A fast-switching runs on API 24.
"${adb_cmd[@]}" shell am force-stop "$pkg"
"${adb_cmd[@]}" pull "$sager_db_path" "$smoke_dir/sager_net.db"
"${adb_cmd[@]}" pull "${sager_db_path}-wal" "$smoke_dir/sager_net.db-wal" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "${sager_db_path}-shm" "$smoke_dir/sager_net.db-shm" >/dev/null 2>&1 || true
python3 - "$smoke_dir/sager_net.db" <<'PYTHON'
import sqlite3
import sys

with sqlite3.connect(sys.argv[1]) as db:
    db.execute("PRAGMA journal_mode=DELETE;")
    updated = db.execute("UPDATE proxy_groups SET isSelector = 1 WHERE name = 'API24Sub'").rowcount
    count = db.execute("SELECT count(*) FROM proxy_entities").fetchone()[0]
    if updated != 1 or count != 2:
        raise SystemExit(f"Unexpected DB state after API 24 subscription import: groups_updated={updated}, proxies={count}")
PYTHON
"${adb_cmd[@]}" push "$smoke_dir/sager_net.db" /data/local/tmp/neko-api24-sager.db
"${adb_cmd[@]}" shell "set -e
  uid_gid=\$(stat -c '%u:%g' '$sager_db_path' 2>/dev/null || ls -ln '$sager_db_path' | awk '{print \$3\":\"\$4}')
  rm -f '${sager_db_path}-wal' '${sager_db_path}-shm'
  cat /data/local/tmp/neko-api24-sager.db > '$sager_db_path'
  chown \"\$uid_gid\" '$sager_db_path'
  restorecon '$sager_db_path' 2>/dev/null || true
  rm -f /data/local/tmp/neko-api24-sager.db"

# 6. Connect VPN on API 24 -> exercises InstallSecretStore (atomicReplaceFile / Os.rename), selector A -> B -> A, and SOCKS HTTPS.
"${adb_cmd[@]}" shell am start -W -n "$activity"
tap_view text 'API24-Node-A'
tap_view resource-id "$pkg:id/fab"

connected_ok=false
for ((attempt=0; attempt<20; attempt++)); do
  if xml=$(ui_dump); then
    if find_view_coords text 'Connected, tap to check connection' "$xml" >/dev/null 2>&1; then
      connected_ok=true
      break
    fi
    if [[ "$xml" == *"com.android.vpndialogs"* ]]; then
      if coords=$(find_view_coords resource-id android:id/button1 "$xml" 2>/dev/null); then
        read -r vx vy <<< "$coords"
        "${adb_cmd[@]}" shell input tap "$vx" "$vy"
      fi
    fi
  fi
  sleep 1
done
if [[ "$connected_ok" != "true" ]]; then
  echo "VPN failed to reach Connected state on Android 7.0 (API 24)." >&2
  "${adb_cmd[@]}" logcat -d -t 150 >&2 || true
  exit 1
fi

"${adb_cmd[@]}" shell "test -s '$data_dir/no_backup/clash_api_secret'"
printf 'Verified InstallSecretStore Os.rename atomic secret creation on Android 7.0 (API 24).\n'

# Exercise Selector A -> B -> A fast-switch while connected, then run HTTPS check and download speed test.
tap_view text 'API24-Node-B'
sleep 1
tap_view text 'API24-Node-A'
sleep 1
tap_view text 'Connected, tap to check connection'
wait_for_view text-prefix 'Success: HTTPS handshake took ' >/dev/null
tap_view resource-id "$pkg:id/profile_speed_test"
wait_for_view text-prefix '↓ ' >/dev/null

grep -Fq 'SOCKS CONNECT neko-smoke.test:18443' "$smoke_dir/fixture.log"
grep -Fq '"GET /check HTTP/1.1" 204' "$smoke_dir/fixture.log"
grep -Fq 'served test download' "$smoke_dir/fixture.log"
printf 'Signed %s passed full Android 7.0 (API 24) atomic file, subscription, selector A->B->A, VPN, and HTTPS smoke suite.\n' "$expected_version"
