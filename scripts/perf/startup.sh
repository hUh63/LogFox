#!/usr/bin/env bash
#
# Cold-start baseline for LogFox.
#
# Usage:
#   scripts/perf/startup.sh                 # 5 cold starts, prints every run + the median
#   RUNS=10 scripts/perf/startup.sh
#   PKG=com.f0x1d.logfox ACT=com.f0x1d.logfox/.presentation.ui.activity.MainActivity ...
#
# Requires: adb on PATH, exactly one device/emulator attached, the app installed.
#
# What to compare: the "TotalTime" value (ms) reported by `am start -W`. Keep the device awake
# (`adb shell svc power stayon true`) and plugged in; a throttled device makes the numbers
# meaningless. Compare the same device before and after a change, never two devices.
set -euo pipefail

PKG="${PKG:-com.f0x1d.logfox}"
ACT="${ACT:-$PKG/.presentation.ui.activity.MainActivity}"
RUNS="${RUNS:-5}"

if ! command -v adb >/dev/null 2>&1; then
  echo "adb not found on PATH" >&2
  exit 1
fi

devices=$(adb devices | awk 'NR>1 && $2=="device"' | wc -l | tr -d ' ')
if [ "$devices" != "1" ]; then
  echo "expected exactly one device, found $devices" >&2
  exit 1
fi

adb shell svc power stayon true >/dev/null 2>&1 || true

echo "cold-start of $ACT x$RUNS"

values=""
for i in $(seq 1 "$RUNS"); do
  adb shell am force-stop "$PKG"
  # A force-stop followed immediately by a start can be throttled by the system; give the
  # package manager a moment so the number reflects the app, not the kill
  sleep 1

  out=$(adb shell am start -W -n "$ACT" | tr -d '\r')
  total=$(printf '%s\n' "$out" | awk -F': ' '/^TotalTime:/ {print $2}')
  wait_time=$(printf '%s\n' "$out" | awk -F': ' '/^WaitTime:/ {print $2}')

  if [ -z "$total" ]; then
    echo "run $i: no TotalTime in output:" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi

  echo "run $i: TotalTime=${total}ms WaitTime=${wait_time}ms"
  values="$values $total"
done

printf '%s\n' "$values" | tr ' ' '\n' | sed '/^$/d' | sort -n | awk '
  { v[NR] = $1 }
  END {
    if (NR == 0) exit
    median = (NR % 2) ? v[(NR + 1) / 2] : (v[NR / 2] + v[NR / 2 + 1]) / 2
    printf "min=%dms median=%dms max=%dms (n=%d)\n", v[1], median, v[NR], NR
  }'
