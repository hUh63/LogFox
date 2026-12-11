# Performance notes

Everything here is about the log screen and the MCP server, because those are the two places
where LogFox does sustained work: the list renders a rotating buffer of up to 60k rows at ~3 Hz,
and the MCP server scans that buffer on request.

## How to measure (device required)

Two scripts do the measuring, so a change can be compared before/after on the same device:

```bash
bash scripts/perf/startup.sh     # cold start, 5 runs, prints min/median/max TotalTime
bash scripts/perf/frames.sh      # resets gfxinfo, scrolls 12 times, prints jank + percentiles
```

Rules that make the numbers mean something:

- Same device, same build type (`release`), same number of runs/swipes.
- Device plugged in and screen kept on (`adb shell svc power stayon true`, done by the script).
- Run from a force-stopped app; a warm start measures something else.
- The list must actually be receiving lines (a backend that delivers nothing makes the frame
  numbers meaningless — `frames.sh` prints a hint when the swipe count is suspiciously low).

`frames.sh` reads `90th percentile` as the primary number: on a 60 Hz panel the budget is
16.7 ms per frame, and the p90 is what the user feels while scrolling. `Janky frames` is the
secondary number.

## Baseline profile

The project does not ship a `baseline-prof.txt` yet: a profile is only worth using when it is
generated on a device (it encodes which methods actually ran during startup/scroll), and the
build here is produced by CI without an emulator. There are two supported ways to add one, both
needing a machine with a device:

1. **Android Studio** — Run → Edit Configurations → *Baseline Profile* (Android Studio Ladybug
   and newer generates and installs it for you). Commit the produced
   `app/src/main/baseline-prof.txt`.
2. **Macrobenchmark module** — add a `:baselineprofile` module with
   `com.android.test` + `androidx.benchmark.macro.junit4.BaselineProfileRule`, run
   `./gradlew :app:generateBaselineProfile`, commit the file. The runner must be a physical
   device or an emulator of the same ABI.

Once `app/src/main/baseline-prof.txt` exists, AGP compiles it into the APK and
`androidx.profileinstaller` (add `implementation("androidx.profileinstaller:profileinstaller")`
if it is not on the classpath yet) installs it on first run. Nothing else changes.

Do **not** hand-write a profile: entries that do not match real methods are ignored, so a made-up
file looks like an optimisation while doing nothing.

## What has already been optimised (for regression hunting)

Log list:

- Rows are reused per log-line id (`LogsViewStateMapper.itemCache`) and formatted only when one of
  their real inputs changes (values, text size, expanded, selected).
- The refresh pass is incremental: the buffer only appends at the tail and evicts from the head,
  so only new lines are filtered/mapped; the previous snapshot is proven to be a slice of the new
  one by comparing the head, tail and middle line *by identity*.
- Rendered rows are a chunked immutable window (`LogRows`, 256 rows per block): appending touches
  the tail block and the block pointer array, evicting moves a head offset. Nothing copies the
  whole window per tick anymore.
- The adapter applies the change the window reports (`RowsChange`) with `removeFirst/removeLast/
  addLast` on an `ArrayDeque`; a full rebuild happens only when the change cannot be described.
- Level filtering runs inside the same incremental pass (it used to rebuild the visible list in
  the fragment on every tick).
- The list has no item animator, a 50-view recycled pool, and follow-tail state is explicit
  (not inferred from scroll position), so a refresh does not scroll a list the user is reading.

Buffer and service:

- The buffer hands out a cached snapshot per update cycle, so several consumers in one tick share
  one copy.
- Line ids are strictly increasing, so "what is new" is a binary search, not a scan of the whole
  buffer.
- Selection/expansion sets are pruned only when the head actually moved, which also keeps their
  identity stable so the mapper can reuse rows.

MCP server:

- `tools/list` and the help document are serialised once per server instance.
- All read tools share one query spec (`LogQuerySpec`) and one id-window scan; `read_logs` with
  `wait_ms` long-polls the existing buffer flow instead of polling on a timer.
- Note listings/searches are paged in SQLite with `substr()` truncation, so a large note body
  never crosses into the JVM just to be cut there.
- Regular expressions that could backtrack exponentially are evaluated by a linear-time engine
  (see `LinearRegex.kt`), so no scan/line length limits are needed.

## Known cost drivers that are not bugs

- Formatting a line is the expensive part of adding rows (`formatOriginal` builds a String and
  formats the timestamp). It happens once per new line, never per refresh.
- `dumpsys`-style aggregation tools (`log_stats`, `log_timeline`) walk the buffer once per call.
  They are request-driven; a 60k-line pass is a few milliseconds.
