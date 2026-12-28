#!/system/bin/sh
# Pavo fan watchdog. Runs as root, detached from the app, while a Pavo fan loop
# is active. The app touches the heartbeat file every tick; if it goes stale
# (process killed, frozen or crashed) the fan is handed back to the firmware's
# smart curve. Writing fan_mode=4 while it is already 4 does nothing, so the
# mode is bounced through 1 first.
#   $1 = app cache directory, $2 = stale threshold in seconds,
#   $3 = optional fan sysfs directory (lineage pwm-fan hwmon node)
D="$1"
LIMIT="${2:-20}"
FAN="${3:-}"
if [ -z "$FAN" ]; then
  for d in /sys/class/hwmon/hwmon*; do
    [ -f "$d/pwm1" ] && FAN="$d" && break
  done
fi
ARM="$D/pavo-fan-armed"
BEAT="$D/pavo-fan-heartbeat"
PIDF="$D/pavo-fan-watchdog.pid"
LOG="$D/pavo-fan-watchdog.log"

# The app hands us a unique temp script; unlink it once the shell has opened it.
[ -f "$0" ] && rm -f "$0" 2>/dev/null

# One watchdog at a time.
if [ -f "$PIDF" ] && kill -0 "$(cat "$PIDF" 2>/dev/null)" 2>/dev/null; then
  exit 0
fi
echo $$ > "$PIDF"

while [ -f "$ARM" ]; do
  sleep 3
  [ -f "$ARM" ] || break
  now=$(date +%s)
  beat=$(stat -c %Y "$BEAT" 2>/dev/null || echo 0)
  if [ $((now - beat)) -gt "$LIMIT" ]; then
    settings put system fan_mode 1; settings put global fan_mode 1
    sleep 1
    settings put system fan_mode 4; settings put global fan_mode 4
    # LineageOS has no vendor smart-curve daemon; leave the blower at a safe
    # moderate duty instead of stuck at the last curve value.
    if [ -n "$FAN" ] && [ -f "$FAN/pwm1" ]; then
      echo 1 > "$FAN/pwm1_enable" 2>/dev/null
      echo 77 > "$FAN/pwm1" 2>/dev/null
    fi
    echo "$now released: heartbeat $((now - beat))s old" > "$LOG"
    rm -f "$ARM"
    break
  fi
done
rm -f "$PIDF"
