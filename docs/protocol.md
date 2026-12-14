# Protocol (v1)

Sipboard listens on port `4124` and advertises `_sipboard._tcp` over mDNS. There is no authentication:
keep it on a trusted network.

A **source** has retained **state** (key → JSON value) and sends one-off **events**. The panel draws each
value from its shape and keeps the last one until it changes.

## HTTP

For one-off pushes. A body that is not JSON is stored as a string.

| Request | Effect |
|---|---|
| `POST /v1/sources/{source}/state/{key}?name=&kind=` | Set a retained value (`name` and `kind` describe the source) |
| `DELETE /v1/sources/{source}/state/{key}` | Remove a value |
| `DELETE /v1/sources/{source}` | Forget a source |
| `POST /v1/sources/{source}/events/{name}` | One-off event |
| `GET /v1/sources` | Sources with their keys |
| `GET`, `PUT /v1/pages` | Composed pages |
| `GET`, `PUT /v1/settings` | Panel settings; `PUT` takes a partial object |
| `PUT`, `PATCH`, `GET`, `DELETE /v1/connectors/{name}` | Connector config; `GET` leaves the token out, `PATCH` merges top-level fields |

## WebSocket

`ws://<panel>:4124/v1/ws`, for live sources. The source shows offline while its socket is closed.

| Direction | Message |
|---|---|
| source → panel | `{"type": "hello", "protocol": 1, "source": {"id", "name", "kind"}}`, first |
| source → panel | `{"type": "state", "key", "value"}`; a `null` value removes the key |
| source → panel | `{"type": "event", "name", "data"}` |
| panel → source | `{"type": "welcome", "panel", "protocol"}` |
| panel → source | `{"type": "action", "key", "item", "data"}` when an item with a `tap` field is tapped: `item` is its `id`, `data` its `tap` |

## Value shapes

| Shape | Drawn as |
|---|---|
| Array of objects, or `{"items": [...], "empty"}` | List. A row reads `title`/`name`/`label`, `subtitle`/`project`, `activity`/`detail`, `status`/`state`; `needsYou`/`alert` pins and highlights it; `color` (`#RRGGBB`) replaces the status colour. A row with `more` opens a sheet when tapped (below). At the bottom of a page column, the rows that do not fit are left out, so a source can send more than a card holds. `empty` is shown when there is no row |
| Number, or `{"value", "unit", "label", "status"}` | Big stat, coloured by `status` when it is one of the words below |
| `{"value", "label", "items": [...]}` | Stat above a list |
| `{"series": [{"name", "points": [[epochMs, value], ...]}], "unit", "label"}` | Line chart; `unit` is `%`, `bytes` or any text |
| `{"switch", "label", "summary", "tap", "parts": [{"id", "label", "switch", "tap"}]}` | Switch tile; each part is a chip of its own |
| `{"buttons": [{"label", "style", "tap"}], "detail"}` | Big buttons; `style: "primary"` stands out |
| `{"media": {"label", "state", "title", "artist", "album", "device", "art", "duration", "position", "positionAt"}, "controls": [{"id", "tap"}]}` | Player with cover, progress and controls. `state: "playing"` moves the progress from `position` (s) read at `positionAt` (epoch ms); control ids are `previous`, `playPause`, `next` |
| `{"agenda": [{"title", "start", "end", "allDay", "calendar", "location"}], "calendars": [...], "max"}` | Agenda by day; the event under way or starting within 4 hours is called out with a countdown. Times are epoch ms; each calendar takes a colour in the order of `calendars`; `max` rows (default 5) |
| `{"print": {"state", "label", "file", "thumbnail", "progress", "elapsed", "left", "layer", "layers", "message", "temps": [{"name", "value", "target"}]}}` | 3D print: thumbnail, progress (0 to 1), time left and when it ends, temperatures. `state` is Klipper's (`printing`, `paused`, `complete`, `error`…); times in seconds |
| `{"condition", "temperature", "unit", "humidity", "wind", "forecast": [{"t", "day", "condition", "high", "low"}]}` | Weather; `day` overrides the day name |
| `{"map": {"lat", "lon", "zoom", "tiles", "labels", "tileSize", "scale", "overlay": [{"t", "tiles"}], "overlayMaxZoom", "faint", "attribution"}, "label"}` | Map centred on a point, marked. `tiles`, `labels` and each overlay frame are `{z}/{x}/{y}` tile URLs drawn at `scale` times `tileSize` px (256); the overlay frames loop (`t` in epoch ms), stretched from `overlayMaxZoom`, under the labels. `faint` (`#RRGGBB`) recolours the overlay's translucent pixels. Grows like a chart at the bottom of a column |
| `{"broadcast": {"live", "channel", "title", "category", "since", "viewers", "peak", "image", "avatar", "history"}}` | Stream: preview `image` with a LIVE pill and the time since `since` (epoch ms), then the viewers at each poll (`history`) as a curve that grows like a chart. Offline, the curve is the last stream's |
| `{"chat": [{"id", "user", "color", "badge", "text", "emotes": [{"from", "to", "image"}], "action", "notice"}]}` | Chat, oldest first: the latest messages that fit, the newest at the bottom. `emotes` replace `text` from `from` to `to` (UTF-16 offsets, end excluded) with a picture; `badge` is `broadcaster`, `moderator` or `vip`; `action` is a `/me`; `notice` is a line from the service (a sub, a raid) shown above the user's `text` |
| String | Text |
| Any other object | Key/value table |

### Item sheets

An item with `more` shows a chevron; a tap opens a sheet over the page, which follows the source's
updates and closes when the item goes away or after a minute untouched. Rotation waits meanwhile.

```json
{"id": "a1", "title": "Refactor billing", "status": "working", "more": {
  "subtitle": "api · refactor/billing",
  "progress": {"done": 3, "total": 5, "label": "Moving invoice totals"},
  "blocks": [{"label": "Last reply", "text": "..."}, {"label": "Background", "items": [{"title": "pg_upgrade", "status": "running"}]}],
  "facts": [{"label": "Model", "value": "Opus 5.5"}, {"label": "Cost", "value": "$4.12"}]
}}
```

A block holds `text` or `items` (drawn as a list). Every field is optional.

A `status` of `working`, `up`, `ok`, `passing`, `downloading` or `playing` is green; `waiting`, `warning`, `pending`,
`queued`, `missing`, `buffering`, `late`, `outofsync` or `restarted` amber; `error`, `down`, `failing`, `critical`,
`blocked`, `degraded` or `crashloop` red. In a narrow column the status moves under the title.

## Pages

```json
[{"id": "today", "title": "Today", "columns": 2, "focusWhen": {"source": "<source id>", "key": "<key>"}, "widgets": [
  {"source": "<source id>", "key": "<key>", "title": "<optional>", "span": "full", "column": 1}
]}]
```

`span` is optional: `"tile"` sums the value up in a small tile in the row under the columns (a number, or one dot per
list item with a count by status, or the list's `empty` text); `"full"` takes a whole row. `column` (from 1) pins a widget to a column; the others
go to the shortest one. Charts stacked in a column share its height.

`focusWhen` brings the page forward while that value is on (`true`, a non-zero number, `"on"` or `"live"`); rotation
then comes back to it instead of moving on. A Twitch page with `{"source": "twitch", "key": "live"}` shows up when the
stream starts.

## Settings

| Key | Default | Meaning |
|---|---|---|
| `rotate` | `true` | Turn the pages |
| `rotateSeconds` | `20` | Seconds per page, 3 to 3600 |
| `sourcePages` | `true` | One page per source after the composed pages |
| `brightness` | `1.0` | Held while the panel is shown; `null` leaves it to the system |
| `screenOff` | `null` | `{"entity", "from": "20:00", "until": "07:00", "idleSeconds": 120}` |
