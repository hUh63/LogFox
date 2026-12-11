#!/usr/bin/env bash
#
# Frame-timing baseline for the log list.
#
# Usage:
#   scripts/perf/frames.sh            # reset, scroll for ~6 s, print the jank summary
#   SWIPES=20 scripts/perf/frames.sh
#
# How it works: `dumpsys gfxinfo <pkg> reset` clears the frame history, the script then sends a
# sequence of swipes (up the list and back down, so both the "new rows at the tail" path and the
# "read history" path are exercised) and finally reads the aggregated frame stats.
#
# Read: "Janky frames" (percentage) and "90th percentile" (ms). On a 60 Hz panel a frame budget is
# 16.7 ms, so the 90th percentile is the number that decides whether scrolling feels smooth.
# Compare the same device with the same number of swipes.
set -euo pipefail

PKG="${PKG:-com.f0x1d.logfox}"
SWIPES="${SWIPES:-12}"

if ! command -v adb >/dev/null 2>&1; then
  echo "adb not found on PATH" >&2
  exit 1
fi

size=$(adb shell wm size | tr -d '\r' | awk -F': ' '/Physical size/ {print $2}')
width=${size%x*}
height=${size#*x}

# Swipe inside the list: from 75% to 25% of the height (and back) at mid-screen width
x=$((width / 2))
top=$((height * 75 / 100))
bottom=$((height * 25 / 100))

adb shell dumpsys gfxinfo "$PKG" reset >/dev/null

for i in $(seq 1 "$SWIPES"); do
  if [ $((i % 2)) -eq 0 ]; then
    adb shell input swipe "$x" "$bottom" "$x" "$top" 120
  else
    adb shell input swipe "$x" "$top" "$x" "$bottom" 120
  fi
done

# The stats are written asynchronously; give the system a moment
sleep 1

adb shell dumpsys gfxinfo "$PKG" | tr -d '\r' | grep -E \
  "Total frames rendered|Janky frames|Number Missed Vsync|50th percentile|90th percentile|95th percentile|99th percentile|HISTOGRAM" || true

cat <<'EOF'

HINT: if "Total frames rendered" is tiny, the swipes did not reach the list - open the Logs tab
(and make sure a backend is actually delivering lines) before running this.
EOF
