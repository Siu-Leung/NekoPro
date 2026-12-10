#!/usr/bin/env bash
set -euo pipefail

# Empirical Android 7.0 (API 24, inside API 21-25) runtime gate on the signed release APK.
# Exercises API 21 atomic file paths (`SubscriptionConfigStore`, `InstallSecretStore`, `ca.pem`),
# File <-> Room lockstep subscription import, Selector UI fast-switch (`A -> B`) + Clash Dashboard
# API switch (`B -> A`), notification/DataStore reconciliation, distinct SOCKS wire egress, and
# `A12` per-profile traffic settlement.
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

# Suppress background AOSP/GMS app crash dialogs (e.g. "Messenger has stopped" on API 24)
# and clear logcat so we can assert zero AndroidRuntime crashes for moe.nb4a.siu at the end.
"${adb_cmd[@]}" shell settings put global hide_error_dialogs 1 >/dev/null 2>&1 || true
"${adb_cmd[@]}" logcat -c || true

smoke_dir=$(mktemp -d)
fixture_pid=
cleanup() {
  "${adb_cmd[@]}" forward --remove-all >/dev/null 2>&1 || true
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
  local attr=$1 value=$2 xml result aerr_coords ax ay
  for ((attempt=0; attempt<20; attempt++)); do
    if xml=$(ui_dump); then
      if result=$(find_view_coords "$attr" "$value" "$xml"); then
        printf '%s\n' "$result"
        return 0
      fi
      if [[ "$xml" == *"android:id/aerr_close"* && "$xml" != *"Neko"* && "$xml" != *"$pkg"* ]]; then
        if aerr_coords=$(find_view_coords resource-id android:id/aerr_close "$xml" 2>/dev/null); then
          read -r ax ay <<< "$aerr_coords"
          "${adb_cmd[@]}" shell input tap "$ax" "$ay" || true
        fi
      fi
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

wait_for_clash_selector() {
  local expected_now=$1 secret=$2
  python3 - "$expected_now" "$secret" <<'PYTHON'
import json
import sys
import time
import urllib.request

expected, secret = sys.argv[1], sys.argv[2]
deadline = time.time() + 12.0
last_payload = None
while time.time() < deadline:
    try:
        req = urllib.request.Request(
            "http://127.0.0.1:19090/proxies/proxy",
            headers={"Authorization": f"Bearer {secret}"},
        )
        with urllib.request.urlopen(req, timeout=2.5) as resp:
            last_payload = json.loads(resp.read().decode("utf-8"))
            if last_payload.get("now") == expected:
                sys.exit(0)
    except Exception as exc:
        last_payload = str(exc)
    time.sleep(0.4)
raise SystemExit(f"Clash API /proxies/proxy did not reach now={expected!r}; last={last_payload!r}")
PYTHON
}

wait_for_notification_title() {
  local expected_title=$1 dump
  for ((attempt=0; attempt<12; attempt++)); do
    dump=$("${adb_cmd[@]}" shell dumpsys notification --noredact 2>/dev/null | tr -d '\r' || true)
    if [[ -z "$dump" || "$dump" == *"Unknown"* ]]; then
      dump=$("${adb_cmd[@]}" shell dumpsys notification 2>/dev/null | tr -d '\r' || true)
    fi
    if python3 -c '
import sys
pkg, expected = sys.argv[1], sys.argv[2]
text = sys.stdin.read()
for block in text.split("NotificationRecord(")[1:]:
    if f"pkg={pkg}" in block and expected in block:
        sys.exit(0)
sys.exit(1)
' "$pkg" "$expected_title" <<< "$dump"; then
      return 0
    fi
    sleep 0.5
  done
  echo "Foreground notification on API 24 did not display title=${expected_title}" >&2
  grep -A 25 "pkg=$pkg" <<< "${dump:-}" >&2 || true
  return 1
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

# 2. Seed Clash API = enabled (forces InstallSecretStore atomic write on VPN start), traffic stats, test URLs, and fixture CA.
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
            ("profileTrafficStatistics", 1, b"\x01"),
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

# 3. Start local HTTPS + dual SOCKS5 (18080 for Node-A, 18081 for Node-B) + /sub.yaml fixture on host.
python3 .github/scripts/android-smoke-fixture.py "$smoke_dir/cert.pem" "$smoke_dir/key.pem" > "$smoke_dir/fixture.log" 2>&1 &
fixture_pid=$!
for ((attempt=0; attempt<20; attempt++)); do
  if grep -Fq 'fixture ready' "$smoke_dir/fixture.log"; then break; fi
  kill -0 "$fixture_pid"
  sleep 0.25
done
grep -Fq 'fixture ready' "$smoke_dir/fixture.log"

"${adb_cmd[@]}" shell "appops set '$pkg' ACTIVATE_VPN allow 2>/dev/null || cmd appops set '$pkg' ACTIVATE_VPN allow 2>/dev/null || true"

# 4. Import HTTPS Clash YAML subscription on API 24 -> exercises SubscriptionConfigStore (atomicReplaceFile / Os.rename)
# and SubscriptionCommitCoordinator File <-> Room lockstep commit.
"${adb_cmd[@]}" shell "am start -W -n '$activity' -a android.intent.action.VIEW -d 'clash://install-config?url=https%3A%2F%2F10.0.2.2%3A18443%2Fsub.yaml&name=API24Sub'"
wait_for_view text 'Import subscription' >/dev/null
tap_view resource-id android:id/button1

sub_written=false
for ((attempt=0; attempt<25; attempt++)); do
  if grep -Fq 'served test subscription' "$smoke_dir/fixture.log" &&
     "${adb_cmd[@]}" shell "ls '$data_dir/no_backup/subscription_configs'/group_*.conf '$data_dir/no_backup/subscription_configs'/group_*.meta.json >/dev/null 2>&1"; then
    "${adb_cmd[@]}" pull "$sager_db_path" "$smoke_dir/sager_check.db" >/dev/null 2>&1 || true
    "${adb_cmd[@]}" pull "${sager_db_path}-wal" "$smoke_dir/sager_check.db-wal" >/dev/null 2>&1 || true
    "${adb_cmd[@]}" pull "${sager_db_path}-shm" "$smoke_dir/sager_check.db-shm" >/dev/null 2>&1 || true
    if python3 -c '
import sqlite3, sys
with sqlite3.connect(sys.argv[1]) as db:
    sys.exit(0 if db.execute("SELECT count(*) FROM proxy_entities").fetchone()[0] == 2 else 1)
' "$smoke_dir/sager_check.db" >/dev/null 2>&1; then
      sub_written=true
      break
    fi
  fi
  sleep 1
done
if [[ "$sub_written" != "true" ]]; then
  echo "SubscriptionConfigStore atomic file or Room commit failed/timed out on API 24." >&2
  "${adb_cmd[@]}" shell ls -la "$data_dir/no_backup" "$data_dir/no_backup/subscription_configs" >&2 || true
  "${adb_cmd[@]}" logcat -d -t 120 >&2 || true
  exit 1
fi

"${adb_cmd[@]}" shell "cat '$data_dir/no_backup/subscription_configs'/group_*.conf" > "$smoke_dir/sub.conf"
"${adb_cmd[@]}" shell "cat '$data_dir/no_backup/subscription_configs'/group_*.meta.json" > "$smoke_dir/sub.meta"
python3 - "$smoke_dir/sub.conf" "$smoke_dir/sub.meta" <<'PYTHON'
import pathlib
import sys

conf = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
meta = pathlib.Path(sys.argv[2]).read_text(encoding="utf-8")
if "API24-Node-A" not in conf or "API24-Node-B" not in conf:
    raise SystemExit(f"Unexpected subscription conf content: {conf!r}")
if "revision=1" not in meta:
    raise SystemExit(f"Expected revision=1 in subscription meta: {meta!r}")
PYTHON
printf 'Verified SubscriptionConfigStore Os.rename atomic snapshot (revision=1) & Room lockstep on Android 7.0 (API 24).\n'

# 5. Enable Selector mode on API24Sub and focus MainActivity on API24Sub / API24-Node-A.
"${adb_cmd[@]}" shell am force-stop "$pkg"
rm -f "$smoke_dir/sager_net.db" "$smoke_dir/sager_net.db-wal" "$smoke_dir/sager_net.db-shm"
rm -f "$smoke_dir/configuration.db" "$smoke_dir/configuration.db-wal" "$smoke_dir/configuration.db-shm"
"${adb_cmd[@]}" pull "$sager_db_path" "$smoke_dir/sager_net.db"
"${adb_cmd[@]}" pull "${sager_db_path}-wal" "$smoke_dir/sager_net.db-wal" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "${sager_db_path}-shm" "$smoke_dir/sager_net.db-shm" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "$db_path" "$smoke_dir/configuration.db"
"${adb_cmd[@]}" pull "${db_path}-wal" "$smoke_dir/configuration.db-wal" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "${db_path}-shm" "$smoke_dir/configuration.db-shm" >/dev/null 2>&1 || true

db_ids=$(python3 - "$smoke_dir/sager_net.db" "$smoke_dir/configuration.db" <<'PYTHON'
import sqlite3
import struct
import sys

sager_path, config_path = sys.argv[1], sys.argv[2]
with sqlite3.connect(sager_path) as db:
    db.execute("PRAGMA journal_mode=DELETE;")
    row = db.execute("SELECT id FROM proxy_groups WHERE name = 'API24Sub'").fetchone()
    if not row:
        raise SystemExit("API24Sub group missing in sager_net.db")
    gid = row[0]
    updated = db.execute("UPDATE proxy_groups SET isSelector = 1 WHERE id = ?", (gid,)).rowcount
    proxies = db.execute(
        "SELECT id, socksBean FROM proxy_entities WHERE groupId = ? ORDER BY userOrder ASC, id ASC",
        (gid,),
    ).fetchall()
    if updated != 1 or len(proxies) != 2:
        raise SystemExit(f"Unexpected DB state: updated={updated}, proxies={len(proxies)}")
    (id_a, blob_a), (id_b, blob_b) = proxies
    # Kryo UTF-8 sets bit 7 on the final ASCII char ('A' -> 0xC1, 'B' -> 0xC2).
    if b"API24-Node-\xc1" not in bytes(blob_a) or b"API24-Node-\xc2" not in bytes(blob_b):
        raise SystemExit("Proxy entity ordering did not match API24-Node-A / API24-Node-B")

with sqlite3.connect(config_path) as cfg:
    cfg.execute("PRAGMA journal_mode=DELETE;")
    cfg.executemany(
        "INSERT OR REPLACE INTO KeyValuePair (key, valueType, value) VALUES (?, 4, ?)",
        [
            ("profileGroup", struct.pack(">q", gid)),
            ("profileId", struct.pack(">q", id_a)),
        ],
    )

print(gid, id_a, id_b)
PYTHON
)
read -r group_id node_a_id node_b_id <<< "$db_ids"

"${adb_cmd[@]}" push "$smoke_dir/sager_net.db" /data/local/tmp/neko-api24-sager.db
"${adb_cmd[@]}" push "$smoke_dir/configuration.db" /data/local/tmp/neko-api24-config.db
"${adb_cmd[@]}" shell "set -e
  uid_gid=\$(stat -c '%u:%g' '$sager_db_path' 2>/dev/null || ls -ln '$sager_db_path' | awk '{print \$3\":\"\$4}')
  rm -f '${sager_db_path}-wal' '${sager_db_path}-shm' '${db_path}-wal' '${db_path}-shm'
  cat /data/local/tmp/neko-api24-sager.db > '$sager_db_path'
  cat /data/local/tmp/neko-api24-config.db > '$db_path'
  chown \"\$uid_gid\" '$sager_db_path' '$db_path'
  restorecon '$sager_db_path' '$db_path' 2>/dev/null || true
  rm -f /data/local/tmp/neko-api24-sager.db /data/local/tmp/neko-api24-config.db"

# 6. Connect VPN on API 24 -> exercises InstallSecretStore (clash_api.secret via Os.rename),
# UI fast-switch A -> B, Clash Dashboard API switch B -> A, notification/DataStore sync, and A12 traffic settlement.
"${adb_cmd[@]}" shell am start -W -n "$activity"
wait_for_view text 'API24-Node-A' >/dev/null
wait_for_view text 'API24-Node-B' >/dev/null
tap_view text 'API24-Node-A'
tap_view resource-id "$pkg:id/fab"

connected_ok=false
for ((attempt=0; attempt<25; attempt++)); do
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
    elif [[ "$xml" == *"android:id/aerr_close"* && "$xml" != *"Neko"* && "$xml" != *"$pkg"* ]]; then
      if coords=$(find_view_coords resource-id android:id/aerr_close "$xml" 2>/dev/null); then
        read -r vx vy <<< "$coords"
        "${adb_cmd[@]}" shell input tap "$vx" "$vy" || true
      fi
    fi
  fi
  sleep 1
done
if [[ "$connected_ok" != "true" ]]; then
  echo "VPN failed to reach Connected state on Android 7.0 (API 24)." >&2
  echo "=== UI dump ===" >&2
  ui_dump >&2 || true
  echo "=== Service dump ===" >&2
  "${adb_cmd[@]}" shell dumpsys activity services "$pkg" >&2 || true
  echo "=== neko.log ===" >&2
  "${adb_cmd[@]}" shell "cat '$data_dir/files/neko.log' '$data_dir/cache/neko.log' 2>/dev/null | tail -n 120" >&2 || true
  echo "=== Filtered logcat ===" >&2
  "${adb_cmd[@]}" logcat -d | grep -iE "nb4a|sager|libcore|gojni|FATAL|AndroidRuntime|System\.err|VpnService|VpnManager|VpnJni|neko" | grep -vE "uiautomator|RuntimeInit|CheckJNI|Shutting down VM" | tail -n 150 >&2 || true
  exit 1
fi

"${adb_cmd[@]}" shell "test -s '$data_dir/no_backup/clash_api.secret'"
clash_secret=$("${adb_cmd[@]}" shell "cat '$data_dir/no_backup/clash_api.secret'" | tr -d '\r\n ')
test -n "$clash_secret"
printf 'Verified InstallSecretStore Os.rename atomic secret creation (clash_api.secret) on Android 7.0 (API 24).\n'

"${adb_cmd[@]}" forward tcp:19090 tcp:9090
"${adb_cmd[@]}" forward tcp:17890 tcp:7890

# 6a. Verify initial selector state is API24-Node-A and transfer 1 MiB through mixed-in -> TAG_PROXY -> Node-A (:18080).
wait_for_clash_selector 'API24-Node-A' "$clash_secret"
wait_for_notification_title 'API24-Node-A'
curl --fail --silent --show-error --max-time 25 \
  --socks5-hostname 127.0.0.1:17890 \
  --cacert "$smoke_dir/cert.pem" \
  https://neko-smoke.test:18443/download -o /dev/null
grep -Fq 'SOCKS CONNECT neko-smoke.test:18443' "$smoke_dir/fixture.log"
grep -Fq 'served test download' "$smoke_dir/fixture.log"

# 6b. UI tap fast-switch API24-Node-A -> API24-Node-B (SelectorOnly):
# settles Node-A's 1 MiB download, moves live outbound to Node-B (:18081), and updates notification.
tap_view text 'API24-Node-B'
wait_for_clash_selector 'API24-Node-B' "$clash_secret"
wait_for_notification_title 'API24-Node-B'
curl --fail --silent --show-error --max-time 15 \
  --socks5-hostname 127.0.0.1:17890 \
  --cacert "$smoke_dir/cert.pem" \
  https://neko-smoke.test:18443/check -o /dev/null
grep -Fq 'SOCKS-B CONNECT neko-smoke.test:18443' "$smoke_dir/fixture.log"
printf 'Verified UI SelectorOnly fast-switch A -> B updated Clash API, notification, and live SOCKS-B (:18081) egress.\n'

# 6c. Clash Dashboard API switch API24-Node-B -> API24-Node-A (PUT /proxies/proxy -> selector_OnProxySelected):
# reconciles live outbound back to Node-A (:18080), notification, and DataStore.selectedProxy.
socks_a_before=$(grep -Fc 'SOCKS CONNECT neko-smoke.test:18443' "$smoke_dir/fixture.log")
python3 - "$clash_secret" <<'PYTHON'
import json
import sys
import urllib.request

secret = sys.argv[1]
body = json.dumps({"name": "API24-Node-A"}).encode("utf-8")
req = urllib.request.Request(
    "http://127.0.0.1:19090/proxies/proxy",
    data=body,
    method="PUT",
    headers={
        "Authorization": f"Bearer {secret}",
        "Content-Type": "application/json",
    },
)
with urllib.request.urlopen(req, timeout=5) as resp:
    if resp.status not in (200, 204):
        raise SystemExit(f"Unexpected PUT /proxies/proxy status: {resp.status}")
PYTHON
wait_for_clash_selector 'API24-Node-A' "$clash_secret"
wait_for_notification_title 'API24-Node-A'

tap_view text 'Connected, tap to check connection'
wait_for_view text-prefix 'Success: HTTPS handshake took ' >/dev/null
socks_a_after=$(grep -Fc 'SOCKS CONNECT neko-smoke.test:18443' "$smoke_dir/fixture.log")
if (( socks_a_after <= socks_a_before )); then
  echo "Expected Node-A (:18080) SOCKS connection count to increment after Dashboard switch B -> A ($socks_a_before -> $socks_a_after)" >&2
  exit 1
fi
printf 'Verified Clash Dashboard PUT /proxies/proxy B -> A reconciled notification and live SOCKS (:18080) egress.\n'

# 6d. Disconnect VPN so TrafficLooper.stop() performs final settlement, then assert DataStore & A12 Room attribution.
tap_view resource-id "$pkg:id/fab"
wait_for_view content-desc 'Connect' >/dev/null
sleep 1

rm -f "$smoke_dir/sager_final.db" "$smoke_dir/sager_final.db-wal" "$smoke_dir/sager_final.db-shm"
rm -f "$smoke_dir/config_final.db" "$smoke_dir/config_final.db-wal" "$smoke_dir/config_final.db-shm"
"${adb_cmd[@]}" pull "$sager_db_path" "$smoke_dir/sager_final.db"
"${adb_cmd[@]}" pull "${sager_db_path}-wal" "$smoke_dir/sager_final.db-wal" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "${sager_db_path}-shm" "$smoke_dir/sager_final.db-shm" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "$db_path" "$smoke_dir/config_final.db"
"${adb_cmd[@]}" pull "${db_path}-wal" "$smoke_dir/config_final.db-wal" >/dev/null 2>&1 || true
"${adb_cmd[@]}" pull "${db_path}-shm" "$smoke_dir/config_final.db-shm" >/dev/null 2>&1 || true

python3 - "$smoke_dir/sager_final.db" "$smoke_dir/config_final.db" "$node_a_id" "$node_b_id" <<'PYTHON'
import sqlite3
import struct
import sys

sager_path, config_path, id_a, id_b = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
with sqlite3.connect(config_path) as cfg:
    row = cfg.execute("SELECT value FROM KeyValuePair WHERE key = 'profileId'").fetchone()
    if not row:
        raise SystemExit("profileId missing in configuration.db")
    selected_id = struct.unpack(">q", row[0])[0]
    if selected_id != id_a:
        raise SystemExit(f"Expected DataStore.selectedProxy={id_a} after Dashboard B->A switch, got {selected_id}")

with sqlite3.connect(sager_path) as db:
    tx_a, rx_a = db.execute("SELECT tx, rx FROM proxy_entities WHERE id = ?", (id_a,)).fetchone()
    tx_b, rx_b = db.execute("SELECT tx, rx FROM proxy_entities WHERE id = ?", (id_b,)).fetchone()
    if rx_a < 900_000:
        raise SystemExit(f"Expected API24-Node-A rx >= 900000 (1 MiB download settled on A->B switch), got tx={tx_a}, rx={rx_a}")
    if rx_b <= 0 or rx_b >= 65_536:
        raise SystemExit(f"Expected API24-Node-B 0 < rx < 65536 (/check only, without stealing A's 1 MiB), got tx={tx_b}, rx={rx_b}")
    print(f"Verified A12 traffic attribution in Room: Node-A tx={tx_a} rx={rx_a}, Node-B tx={tx_b} rx={rx_b}")
PYTHON

fatal_logs=$("${adb_cmd[@]}" logcat -d -s AndroidRuntime:E 2>/dev/null | tr -d '\r' || true)
if grep -Fq "Process: $pkg" <<< "$fatal_logs"; then
  echo "Detected AndroidRuntime crash in $pkg on Android 7.0 (API 24):" >&2
  printf '%s\n' "$fatal_logs" >&2
  exit 1
fi

printf 'Signed %s passed full Android 7.0 (API 24) atomic file, subscription lockstep, UI+Dashboard selector reconciliation, A12 traffic settlement, and HTTPS smoke suite.\n' "$expected_version"
