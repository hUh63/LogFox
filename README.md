# LogFox

<img src="./app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" width="200" />

Yet another LogCat reader for Android

[![license](https://img.shields.io/github/license/F0x1d/LogFox)](./LICENSE)
[![release](https://img.shields.io/github/v/release/F0x1d/LogFox)](https://github.com/F0x1d/LogFox/releases/latest)
[![downloads](https://img.shields.io/github/downloads/F0x1d/LogFox/total)](https://github.com/F0x1d/LogFox/releases/latest)

## Features

- [Shizuku](https://shizuku.rikka.app/), Root & ADB support
- Record logs and export to ZIP with device info
- Observe and get notifications about Java/JNI crashes and ANRs
- Powerful filters for logs
- Accessibility support
- Material You design

## Download

<a href="https://f-droid.org/packages/com.f0x1d.logfox">
    <img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png"
         alt="Get it on F-Droid"
         height="80" />
</a>

## Screenshots

<p align="center">
  <img src="./metadata/en-US/images/phoneScreenshots/1.png" width="30%" />
  <img src="./metadata/en-US/images/phoneScreenshots/2.png" width="30%" />
  <img src="./metadata/en-US/images/phoneScreenshots/3.png" width="30%" />
  <img src="./metadata/en-US/images/phoneScreenshots/4.png" width="30%" />
  <img src="./metadata/en-US/images/phoneScreenshots/5.png" width="30%" />
</p>

## MCP Server

This fork merges the MCP (Model Context Protocol) server from the `LogFox_1.1`
build into the current code base: LogFox can serve its logs, filters and query
state to AI clients over Streamable HTTP (JSON-RPC + SSE notifications) on port
`8765` (configurable in Settings → Service → MCP Server).

Endpoints: `POST /mcp` (Streamable HTTP, `Mcp-Session-Id` from `initialize`),
`GET /mcp` (server-to-client SSE notification stream for a session) and
`DELETE /mcp` (end a session), `GET /logs` (SSE log stream), `POST /logs/clear`,
`GET /query`, `POST /query/set`, `GET /filters`, `GET /tools`
(`?detail=names|brief|full`), `POST /tools/{name}/call`, `GET /exports/{name}`
(download a file written by `export_logs`), `GET /health`, `GET /help` (also
`GET /`). The legacy HTTP+SSE endpoints (`/sse`, `/messages`) are not served.

Tools (exactly what `tools/list` reports): `read_logs` (including the long-poll
`wait_ms`), `search_logs`, `log_stats`, `log_timeline`, `search_and_stats`,
`get_stored_logs`, `query`, `notes`, `clear_logs`, `crashes`, `process_info`,
`server_info` (which also reports the enabled filters), `export_logs`,
`dns_events`, `http_transactions`, `ui_dump`, `activity_chain`, `pcap`,
`apk_scan`, `apk_review`, `dex_classes`, `dex_strings`, `dex_api`,
`virtual_display`, `server_diagnostics`. `tools/list` and `GET /tools` accept
`detail=names|brief|full` (default `full`) to trade detail for context.

Read-only state is also exposed as MCP **resources** (`logfox://status`,
`logfox://buffer`, `logfox://notes`, `logfox://virtual_display`), so a client can
ask for the current buffer range or the enabled filters without spending a tool call.
See [docs/mcp.md](docs/mcp.md).

## ProGuard retrace

Crash dumps of obfuscated builds can be deobfuscated in place: **Crash details → ⋮ →
Retrace: import mapping.txt** stores a `mapping.txt` (class + method + line range parsing,
`Caused by:` headers included) and every crash log is retraced before it is shown, copied,
shared or exported. **Retrace: forget mapping** removes it again.

## Surviving process kills

When another app eats all memory, lmkd kills processes by priority - a foreground service is
still a candidate once cached apps are gone - and everything LogFox had only in memory (the
rolling log buffer, an in-progress crash detection) dies with it.

Two layers keep the logs of such a gap:

* **Detached survival sink** (`/data/local/tmp/logfox-sink/logcat`): while a privileged backend
  (Shizuku or root) is available, LogFox starts a `nohup logcat -v uid -v epoch -f ...` writer
  through that terminal. Its parent is the Shizuku/su daemon rather than LogFox, so it keeps
  writing into a bounded 3 x 1 MB ring after LogFox is killed (root also lowers the writer's OOM
  score). On the next collection start LogFox tails the ring, feeds the lines through the normal
  pipeline (rolling buffer, crash detection + storage, recordings, broadcasts) and continues the
  live stream from the last recovered timestamp. The writer is stopped again on explicit exit
  or stop-logging - a system kill never takes that path, which is why it survives.
* **Sticky service**: `LoggingService` returns `START_STICKY`, so the system recreates it when
  memory frees up; the collector then resumes and recovers the gap from the ring. Explicit exit
  paths call `stopSelf()`/`exitProcess()`, which cancels the sticky restart.

## Virtual display

**Logs → ⋮ → Tools → Virtual display** creates a hidden 720x1280 display through Shizuku's
shell access (the same channel as Settings → Terminal) and puts a live, read-only log window on
it, so the phone stays usable while logs are watched elsewhere. Tapping the entry again stops it
and releases the display; the window also closes itself if the display disappears.

Two hosts ship inside the APK and are deployed to `/data/local/tmp` on first use
(`vd.jar`, from [MerlinShieh/vdisplay-android](https://github.com/MerlinShieh/vdisplay-android)):

* `vd-adaptive.jar` (built by this repo, `tools/vd/VdMain.java`) reads the real main display's
  size and density and creates the virtual display reflectively, so the mirror matches the phone;
* `vd.jar` is the fixed 720x1280 host and is the fallback.

The preview is live: the host **streams** frames. While a preview is open the host encodes every
frame it gets (480 px wide JPEG, reused decode/scale bitmaps so a 1272x2800 display does not
allocate ~14 MB per capture) and pushes it length-prefixed into a FIFO
(`/data/local/tmp/vdisplay.fifo`); the app keeps one long-lived `cat` on that FIFO and decodes
each frame off the main thread into a reused ping-pong bitmap pair, so the frame rate follows the
host encoder (tens of fps) instead of a shell round trip per frame. A static screen gets a
700 ms heartbeat (last/cached frame replayed), so an idle display still opens the preview.
The host runs a two-stage pipeline: a scaler thread decodes+scales the newest frame into one of
two scratch slots while a second thread JPEG-encodes the previous one and writes it to the FIFO,
so scale and encode overlap and frame rate follows the display's own refresh instead of the sum
of both stages. The preview status line shows the measured live fps; display id/geometry are
re-read at most every 750 ms instead of on every frame. When the host cannot stream (legacy jar) or the stream ends,
the dialog falls back to the self-pacing request loop (target 200 ms, host request poll 25 ms,
app poll 50 ms, backoff on failure). The image view is sized from the phone screen (portrait
58 % / landscape 85 %) by default and follows rotation; **Smaller / Fit screen / Larger /
Custom** set an absolute height in dp (persisted across dialog opens).

The display and the log window are independent: the preview dialog's log-window button hides the
window while the display keeps running (a bare display for launched apps, scripts and the
preview), then brings it back with the same filter - `restart` keeps that mode too. MCP does the
same with `start` (`show_logs: false`) and `log_window` (`show: true/false`). Taps and swipes on
the preview are scaled from the downscaled frame (720 px) onto the display's own geometry
(`WxH@DPI`), so a tap lands where it was aimed; MCP `preview` reports the display `width`/`height`
for the same reason.

The preview dialog's **Open app / Back** buttons start any installed app inside the display
(its own task on the display, `NEW_TASK | MULTIPLE_TASK` so an instance open on the phone is
not reused and nothing comes to the fore on the phone), slow drags and flings both become swipes, typed text is sent to the focused field, and tap/swipe on the live frame drive it
there, so a background app can be operated without leaving what the phone is showing; when the
display stops, tasks left on it are finished first so they are not reparented onto the phone's
screen. Its **Restart** reproduces the last start (same filter and `size`), and
**Save as recording** turns the script field into a named recording that replays like a finger
recording. MCP exposes both as `restart` and `record_save`, plus `filter` for the mirrored log
filter and `screenshot` as an alias of `preview`. The log window on the display also applies the
user filters enabled in the app (the lines the list hides are hidden there too) and mirrors the
main list's text size preference (6–24 sp). The display has its **own log recording**, separate
from the app's global recording: an independent session with its own state and file that captures
the lines passing the display's filter (levels/query plus the enabled user filters), runs
alongside the global recording without interfering with it, saves into the Recordings list when
stopped, and is finalized automatically when the display stops or its host disappears.
The preview dialog has a
**Record logs / Stop** button, MCP has `log_record` (`start`/`stop`/`status`) and `start` accepts
`record_logs=true`, and the window's and the preview dialog's status lines show `● REC` while that session is running - so
a bare background display can record logs with the phone idle. and a long
repeating replay can run in the background (`record_play` with `background: true`, polled via
`record_play_status`).

Both hosts are dex (ART does not load Java bytecode: a jar of `.class` files aborts with
`ClassNotFoundException: vd.VdMain`, which is why the adaptive host is compiled with `d8` in
`.github/workflows/build-vdjar.yml`). The adaptive host is tried first, but only after a
`--probe` run: it validates the context, the display service and reflective access to
`createVirtualDisplay` in about a second, so a host that cannot work fails immediately instead
of costing the full timeout. On failure the app stops it, remembers that and switches to the
fixed host from then on. Both need Shizuku installed and LogFox granted; a failure reports the
tail of `/data/local/tmp/vdisplay.log` instead of silently doing nothing.

### Floating log window

**Logs → ⋮ → Tools → Floating logs** opens a small always-on-top panel with the live tail.
Drag the title bar to move it, drag any edge or corner to resize it (the bottom-right corner
has a visible grip), and tap the title to bring the app back to the front. Position and size are
remembered between openings. Only the rows that fit the panel are rendered (instead of a fixed
300-row tail on every tick), and scrolling up to read an earlier line stays where you put it:
the tail is followed only while the view is at the bottom.

### Operating a display that is never on screen

Tapping the running entry opens a live preview (one frame per second, captured by the host
itself from the buffer it already receives). The capture leaves the host as a bounded JPEG
(720 px wide) written to `/data/local/tmp` and is streamed to the app over a process pipe:
it never travels back through a Shizuku binder reply, whose ~1 MB transaction limit broke the
preview as soon as the screen had content (the first blank frame was tiny and worked, every
later one failed). Unchanged frames come from the host's frame cache, so a still display keeps
previewing. Stopping closes the log window first and waits for the host to release the display
before force-killing it, so the window is never reparented onto the main screen; the host
process now exits by itself once its serve loop ends (it used to stay parked in `Looper.loop()`
as a ghost process `pgrep` kept finding). Display state is read with three outcomes (running /
no state file / query failed) so a failed Shizuku call is never mistaken for "not running" and
never kills a live host. The preview refreshes immediately after an action, a stop or a
restart, and the status line names the display (`Live preview 720 x 1584 · display 24`). A tap on the frame is injected at the same display
coordinates, a fling becomes a swipe, and the two text fields run a step script or open an
arbitrary activity on the display:

```
tap 540 1200
swipe 540 1600 540 400
key BACK
text hello
start com.android.settings/.Settings
wait 500
```

The same steps are available to MCP clients through the `virtual_display` tool, which is what
makes the display useful without a user: an agent can start it, launch any activity on it, drive
it and read a captured frame, all without touching the real screen. A whole script runs in one
privileged call, so twenty steps cost one binder round trip.

### Recording a sequence and replaying it

Tapping **Record** in the preview captures every step that succeeds - taps, swipes, keys, texts
and app launches - while you drive the display. **Stop recording** stores it under a timestamp
name; **Replay** runs the newest one again. Recordings are kept in
`files/virtual_display/recordings.json` and are edited as the same script syntax above, so a
recorded run can be corrected by hand and pasted back into the script field (or sent through
MCP). The pauses between steps are recorded too (anything above 80 ms becomes a `wait`), so a
replay keeps the rhythm that let the screen update instead of firing every tap at once. Waits
are honoured by the app with a coroutine delay instead of `sleep` inside the privileged shell
call, so a long script or a repeatedly replayed recording is not limited by one call's budget.
Playback suspends capture, so a replay never records itself, and `speed` on the MCP side
stretches or shortens those waits without touching the coordinates; `repeat` + `interval_ms`
turn a recording into a poll loop. A `text` step that is not printable ASCII is typed by
setting the clipboard and pressing paste (the shell's `input text` only accepts ASCII). The
`preview` tool answer carries the frame as an image content block (downscaled to 720 px), so a
client can actually look at the hidden display.

The display is invisible, so it is driven from the preview dialog: **tap the picture** to tap the
display at that point, **swipe it** to swipe the display. Coordinates are mapped from the captured
frame back to display pixels and injected with `input -d <id>`, which is what makes an off-screen
window usable both by hand and programmatically.

## Log level filter

The `V D I W E F S` row in the logs toolbar filters by level (Verbose, Debug, Info,
Warning, Error, Fatal, Silent). Tapping toggles a level, the active levels appear in the
toolbar subtitle and all buttons off means "show everything". The same row is used in the
filter editor.

Release APKs are built automatically by the `Build APK` workflow
(`.github/workflows/build-mcp-apk.yml`) on every push to `master`, on `v*` tags
(attached to the GitHub release) and on demand from the Actions tab. Every
release is signed with the fixed key committed in [app/keystore](app/keystore/README.md)
(owner `CN=hUh63`, valid for 100 years).

## License

```txt
Copyright (C) 2022-2026 Maksim Zoteev

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program.  If not, see <https://www.gnu.org/licenses/>.
```

## Upstream issues

Status of every [upstream issue](https://github.com/F0x1d/LogFox/issues) in this fork: [docs/upstream-issues.md](docs/upstream-issues.md).
