#!/system/bin/sh
# Pavo fan watchdog. Runs as root, detached from the app, while a Pavo fan loop
# is active. The app touches the heartbeat file every tick; if it goes stale
# (process killed, frozen or crashed) the fan is handed back to the firmware's
# smart curve. Writing fan_mode=4 while it is already 4 does nothing, so the
# mode is bounced through 1 first.
#   $1 = app cache directory, $2 = stale threshold in seconds
D="$1"
LIMIT="${2:-20}"
ARM="$D/pavo-fan-armed"
BEAT="$D/pavo-fan-heartbeat"
PIDF="$D/pavo-fan-watchdog.pid"
LOG="$D/pavo-fan-watchdog.log"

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
    echo "$now released: heartbeat $((now - beat))s old" > "$LOG"
    rm -f "$ARM"
    break
  fi
done
rm -f "$PIDF"
