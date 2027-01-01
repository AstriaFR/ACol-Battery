#!/system/bin/sh
set -eu
BASE=/data/adb/aco_battery_app
RUNTIME=$BASE/runtime
export CLASSPATH=$RUNTIME/bin/daemon.dex.jar
# Pin this supervisor to its own install, including restarts before the bridge commits.
expected=$(sed -n 's/^daemon=//p' "$BASE/update.transaction" 2>/dev/null || true)
if [ -z "$expected" ]; then expected=$(cat "$RUNTIME/daemon.sha256"); fi
[ "${#expected}" -eq 64 ] || exit 1
umask 077
mkdir -p "$BASE"
rm -f "$BASE/daemon.log" "$BASE/daemon.previous.log" 2>/dev/null || true
echo $$ > "$BASE/supervisor.pid"
failures=0
while [ -f "$RUNTIME/bin/daemon.dex.jar" ]; do
  [ "$(cat "$BASE/supervisor.pid" 2>/dev/null)" = "$$" ] || exit 0
  if [ -f "$BASE/update.pending" ] && [ ! -f "$BASE/update.installed" ]; then exit 0; fi
  [ ! -L "$CLASSPATH" ] || exit 1
  sum=$(/system/bin/sha256sum "$CLASSPATH" 2>/dev/null || /system/bin/toybox sha256sum "$CLASSPATH" 2>/dev/null) || exit 1
  [ "${sum%% *}" = "$expected" ] || exit 1
  if [ -f "$BASE/cleanup.request" ]; then
    /system/bin/app_process /system/bin cn.astriafr.acobattery.daemon.Admin cleanup
    exit 0
  fi
  read -r started rest < /proc/uptime
  set +e
  "$RUNTIME/bin/aco-launcher" --supervise-recorder > /dev/null 2>&1
  code=$?
  set -e
  [ "$code" = 73 ] && exit 0
  if [ -f "$BASE/update.pending" ] && [ ! -f "$BASE/update.installed" ]; then exit 0; fi
  if [ -f "$BASE/cleanup.request" ]; then
    /system/bin/app_process /system/bin cn.astriafr.acobattery.daemon.Admin cleanup
    exit 0
  fi
  read -r ended rest < /proc/uptime
  # A stable recorder exit starts a new failure sequence.
  if [ "$((${ended%%.*} - ${started%%.*}))" -ge 300 ]; then failures=0; fi
  failures=$((failures+1))
  if [ "$failures" -gt 5 ]; then
    while ! /system/bin/app_process /system/bin cn.astriafr.acobattery.daemon.Admin wait-retry; do
      sleep 3600
      if dumpsys power | grep -q 'mWakefulness=Awake'; then break; fi
    done
  elif [ "$code" = 75 ]; then sleep 1; else sleep 10; fi
done
