#!/system/bin/sh
# Pavo fan watchdog. Runs as root, detached from the app, while a Pavo fan loop
# is active. The app updates the heartbeat file every tick; if it goes stale
# (process killed, frozen or crashed) the fan is handed back to the firmware's
# smart curve. Writing fan_mode=4 while it is already 4 does nothing, so the
# mode is bounced through 1 first.
#   $1 = app cache directory, $2 = stale threshold in seconds,
#   $3 = fan sysfs directory, $4 = original pwm1_enable, $5 = original pwm1
D="$1"
LIMIT="${2:-20}"
FAN="${3:-}"
ORIG_ENABLE="${4:-2}"
ORIG_PWM="${5:--1}"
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

# One watchdog at a time. Verify the PID really belongs to our script so PID
# reuse after a reboot or process kill cannot make us exit and leave no guard.
if [ -f "$PIDF" ]; then
  old=$(cat "$PIDF" 2>/dev/null)
  if [ -n "$old" ] && kill -0 "$old" 2>/dev/null \
      && tr '\0' ' ' < "/proc/$old/cmdline" 2>/dev/null | grep -q pavo-fan-watchdog; then
    exit 0
  fi
  rm -f "$PIDF"
fi
echo $$ > "$PIDF"

while [ -f "$ARM" ]; do
  sleep 3
  [ -f "$ARM" ] || break
  now=$(date +%s)
  beat=$(cat "$BEAT" 2>/dev/null)
  case "$beat" in
    ''|*[!0-9]*) beat=$(stat -c %Y "$BEAT" 2>/dev/null || echo 0) ;;
  esac
  if [ $((now - beat)) -gt "$LIMIT" ]; then
    settings put system fan_mode 1; settings put global fan_mode 1
    sleep 1
    settings put system fan_mode 4; settings put global fan_mode 4
    # Restore the hwmon enable/duty captured before Pavo first touched the fan
    # instead of leaving a LineageOS pwm-fan stuck in manual mode.
    if [ -n "$FAN" ] && [ -f "$FAN/pwm1" ]; then
      if [ "$ORIG_ENABLE" = "1" ] && [ "$ORIG_PWM" -ge 0 ] 2>/dev/null; then
        echo 1 > "$FAN/pwm1_enable" 2>/dev/null
        echo "$ORIG_PWM" > "$FAN/pwm1" 2>/dev/null
      else
        echo "$ORIG_ENABLE" > "$FAN/pwm1_enable" 2>/dev/null
      fi
    fi
    echo "$now released: heartbeat $((now - beat))s old" > "$LOG"
    rm -f "$ARM"
    break
  fi
done
rm -f "$PIDF"
