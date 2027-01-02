# MCP Server

LogFox exposes its logs to AI clients through a built-in
[MCP](https://modelcontextprotocol.io) (Model Context Protocol) server:
the `read_logs` / `get_stored_logs` style tools that existed in the
`LogFox_1.1` build are merged back into this (2.1.x) code base.

The server is implemented without any extra dependency (plain `ServerSocket`
+ Gson), so it does not affect the size or the startup cost of the app.

## Enabling

Settings → Service → **MCP Server**:

| Preference | Description |
| --- | --- |
| Enable MCP server | Starts / stops the `McpServerService` foreground service |
| Server status | `Running on port N` / `Stopped` / `Failed to start: <reason>` |
| Server port | Port to listen on, `8765` by default, validated to 1024..65535; changing it restarts the server |
| Local link | `http://127.0.0.1:<port>` — tap to copy |
| LAN link | `http://<device-ip>:<port>` — tap to copy (reachable by any device in your network) |

The server binds to `0.0.0.0` and starts automatically on app launch while
the preference is enabled. A foreground notification shows the current port
and allows stopping the server. Tapping the notification opens LogFox.

## Signing

Release builds are signed with the fixed key in `app/keystore` — see
[app/keystore/README.md](../app/keystore/README.md) (owner `CN=hUh63`, 100 years).

## Endpoints

| Path | Method | Description |
| --- | --- | --- |
| `/mcp` | POST | Streamable HTTP JSON-RPC entry: tool responses return directly in the HTTP response body; sessionful requests pass `Mcp-Session-Id` |
| `/mcp` | GET | Server-to-client SSE notification stream (`Accept: text/event-stream` and `Mcp-Session-Id` required; one stream per session, carries notifications only) |
| `/mcp` | DELETE | End the session given by `Mcp-Session-Id` (`204` on success, `400` without the header, `404` for an unknown session) |
| `/logs` | GET | SSE stream of new log lines |
| `/logs/clear` | POST | Clear log buffers |
| `/query` | GET | Current filter query |
| `/query/set` | POST | Set filter query (`{"query": "..."}` or raw text) |
| `/filters` | GET | Enabled filters with their query representation |
| `/tools` | GET | List of MCP tools |
| `/tools/{name}/call` | POST | Call a tool with a JSON arguments object |
| `/health` | GET | Health check |
| `/help` | GET | Endpoint and tool listing |

Protocol & transport: only **Streamable HTTP** on `/mcp` is supported (the legacy HTTP+SSE
endpoints `/sse`, `/mcp/sse`, `/messages`, `/mcp/messages` return 404, and message-token auth is
gone). Supported protocol revisions are `2025-06-18` (sessionful `initialize` negotiation) and
`2026-07-28` (stateless `server/discover` + `params._meta` / header version); `initialize` with
any other requested revision negotiates `2025-06-18`, and `2024-11-05` / `2025-03-26` are not
served on the wire. For session requests, an explicit `Mcp-Protocol-Version` header or
`params._meta` version must match the version negotiated for the session (`400` otherwise).
Envelopes must be JSON objects with `"jsonrpc": "2.0"`: only an absent `id` is a notification
(`202`, no body); `"id": null` is rejected with `-32600`, and malformed JSON with `-32700`.
`initialize` creates a session (`Mcp-Session-Id` response header) only after it succeeds and
never invalidates other live sessions; sessions live in one LRU table (max 64) and are closed
on `DELETE` or eviction. Connections are HTTP/1.1 keep-alive: several requests are served on one
socket (up to 128), so polling tools do not pay a TCP handshake per call.

## Tools

| Tool | Description |
| --- | --- |
| `read_logs` | Read logcat: `mode=snapshot` (default) / `live` / `dump`; `count`, `since_id`, `wait_ms` (long-poll for new lines, one request instead of a polling loop), `id`+`context` for a single line, `level`/`tag`/`contains`/`regex` filters, `compact` output |
| `search_logs` | Search the buffer with a substring or regex, with `context` lines and `since_id` |
| `log_stats` | One pass over the buffer: level histogram, top tags/packages, newest errors |
| `log_timeline` | Aggregate into adaptive time buckets: when did a burst start, level split per bucket |
| `query` | `action=get` / `action=set` the app's filter query |
| `notes` | `action=list` / `search` / `list_lines` / `get` / `get_line` / `create` / `update` / `delete` (listings/search are paged, run in SQLite, and return previews; get/get_line return full text) |
| `clear_logs` | Clear all logcat buffers |
| `get_stored_logs` | Read stored crash and recording logs |
| `server_info` | Protocol, transport, port, buffer size, request statistics and the enabled filters |
| `virtual_display` | Operate the hidden virtual display: `status` / `start` (`show_logs=false` starts a bare display with no log window; `record_logs=true` also starts the display's own log recording) / `stop` / `restart` / `preview` (`screenshot`) / `filter` / `log_window` (`show=true/false` shows or hides the log window on a running display without restarting it) / `log_record` (`command=start|stop|status` drives the display's independent log recording — own session/file, captures the lines passing the display filter (levels/query + enabled user filters), runs alongside the app's global recording, is saved under Recordings and finalized automatically when the display stops; the display window shows a `● REC` indicator while it runs) / `script` / `tap` / `swipe` / `text` / `key` / `launch` (`component` or `package` resolved via `apps`; starts the app in its own task — NEW_TASK|MULTIPLE_TASK — on the display so it runs and is driven there without bringing anything onto the phone's screen) / `apps` (list launchable apps, optional `query`). A display is invisible, so `preview` captures a frame and the input actions drive it; `restart` reuses the filter and size of the last start; `filter` sets the `levels`/`query` mirrored by the log window on the display; `script` runs one step per line (`tap X Y`, `swipe X1 Y1 X2 Y2`, `key BACK`, `text hi`, `start pkg/.Activity`, `wait 500`) in batched privileged calls with app-side waits; `record_start` / `record_stop` / `record_cancel` / `record_list` / `record_get` / `record_save` / `record_play` / `record_play_status` / `record_play_stop` / `record_delete` capture the steps driven in between, store a whole `script` as a named recording, and replay them (`speed` shortens the waits, `repeat`/`interval_ms` run rounds; `background: true` starts the round loop in the app and returns a task id to poll with `record_play_status` / stop with `record_play_stop`). `preview` also reports the display `width`/`height` in its structured payload (the tap coordinate space; the attached image is downscaled and its own pixels are `preview_width`/`preview_height`), and `status` reports `log_window`, `log_recording` and `step_recording` (the `logfox://virtual_display` resource reports `log_window` and `log_recording` too). `preview` returns the frame as an MCP image content block (a 720 px wide JPEG; a screencap fallback is downscaled to the same width) |

Every tool that filters lines accepts the same arguments (`level` as a letter or a name, `tag`
and `contains` case-insensitive, optional `regex`), because they all run the same predicate.

## Resources

Read-only views of the server state, served by `resources/list` and `resources/read`. They are
generated from the same code the tools use, so a resource never drifts from a tool, and a client
can cache them instead of spending a tool call on "what is in the buffer right now".

| URI | Content |
| --- | --- |
| `logfox://status` | Same payload as `server_info`: version, endpoints, counters, enabled filters |
| `logfox://buffer` | `size`, `first_id`, `last_id` - pass `last_id` as `since_id` to `read_logs` |
| `logfox://notes` | The 20 most recent notes, one line each |
| `logfox://virtual_display` | Whether the hidden virtual display is running, its `display_id`, its geometry (`size`, e.g. `1272x2800@560`) and whether the log window is on it (`log_window`) |

## Client configuration

Example for a Streamable HTTP MCP client (phone IP, default port):

```json
{
  "mcpServers": {
    "logfox": {
      "type": "streamable-http",
      "url": "http://<phone-ip>:8765/mcp"
    }
  }
}
```

For clients that only support stdio, bridge it with `mcp-remote`:

```json
{
  "mcpServers": {
    "logfox": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "http://<phone-ip>:8765/mcp", "--transport", "http-only"]
    }
  }
}
```
