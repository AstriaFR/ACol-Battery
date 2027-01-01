#!/system/bin/sh
BASE=/data/adb/aco_battery_app
RUNTIME=$BASE/runtime
if [ -f "$BASE/boot.log" ] && [ "$(wc -c < "$BASE/boot.log" 2>/dev/null || echo 0)" -gt 262144 ]; then : > "$BASE/boot.log"; fi
while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 5; done
matches_daemon() {
  [ -s "$1" ] && [ ! -L "$1" ] && [ "${#2}" -eq 64 ] || return 1
  sum=$(/system/bin/sha256sum "$1" 2>/dev/null || /system/bin/toybox sha256sum "$1" 2>/dev/null) || return 1
  [ "${sum%% *}" = "$2" ]
}
if [ -f "$BASE/update.transaction" ]; then
  RECOVERY="$RUNTIME/update-stage/bin/daemon.dex.jar"
  expected=$(sed -n 's/^daemon=//p' "$BASE/update.transaction")
  matches_daemon "$RECOVERY" "$expected" || exit 1
  CLASSPATH="$RECOVERY" /system/bin/app_process /system/bin cn.astriafr.acobattery.daemon.Admin recover-update boot >> "$BASE/boot.log" 2>&1 || exit 1
fi
attempt=0
while [ "$attempt" -lt 20 ] && [ -f "$RUNTIME/bin/daemon.dex.jar" ]; do
  [ -f "$BASE/initialized" ] && [ ! -e "$BASE/update.transaction" ] && [ ! -e "$BASE/update.pending" ] || exit 1
  matches_daemon "$RUNTIME/bin/daemon.dex.jar" "$(cat "$RUNTIME/daemon.sha256" 2>/dev/null)" || exit 1
  CLASSPATH="$RUNTIME/bin/daemon.dex.jar" /system/bin/app_process /system/bin cn.astriafr.acobattery.daemon.Admin boot >> "$BASE/boot.log" 2>&1
  code=$?
  [ "$code" = 0 ] && exit 0
  attempt=$((attempt+1))
  # Once running, the supervisor alone owns retries of its recorder.
  pid=$(cat "$BASE/supervisor.pid" 2>/dev/null)
  case "$pid" in
    ''|*[!0-9]*) ;;
    *) if [ -r "/proc/$pid/cmdline" ] && tr '\000' '\n' < "/proc/$pid/cmdline" | grep -Fxq "$RUNTIME/service.sh"; then exit 0; fi ;;
  esac
  [ "$attempt" -lt 20 ] || break
  if [ "$attempt" -gt 5 ]; then
    while ! CLASSPATH="$RUNTIME/bin/daemon.dex.jar" /system/bin/app_process /system/bin cn.astriafr.acobattery.daemon.Admin wait-retry >> "$BASE/boot.log" 2>&1; do
      sleep 3600
      [ -f "$RUNTIME/bin/daemon.dex.jar" ] || exit 1
      if dumpsys power | grep -q 'mWakefulness=Awake'; then break; fi
    done
  else
    sleep 15
  fi
done
