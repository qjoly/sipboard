<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo-dark.svg">
    <img src="assets/logo-light.svg" alt="Sipboard" width="420">
  </picture>
</p>

<p align="center">
  <b>A desk dashboard for an Android tablet: your agents, your home and your infra, live at a glance.</b>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white" alt="Android 8.0+">
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin and Jetpack Compose">
  <img src="https://img.shields.io/badge/license-MIT-E4CDB1" alt="MIT license">
</p>

<p align="center">
  <a href="#features">Features</a> ·
  <a href="#install">Install</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#connectors">Connectors</a> ·
  <a href="docs/protocol.md">Protocol</a>
</p>

<p align="center">
  <img src="assets/demo.gif" alt="Sipboard rotating between a Today page (agenda, weather, a rain radar map, a light switch, a music player), a Code page (notifications, agents with one opened to its detail sheet, tiles for reviews and mentions), an Infra page (alerts, disks, CPU and memory by cluster, a 3D print, health tiles), a Series page (episodes coming up, downloads, recent imports), a Movies page (Plex streams, releases coming up, recent additions) and a Twitch page (a live stream, its events and chat)" width="860">
</p>

Sipboard turns an old tablet into a panel that sits next to your coffee. Anything can feed it: a script
with `curl`, a service over WebSocket, or the connectors built in for Home Assistant, Grafana, SigNoz,
GitHub, Klipper printers, the rain radar, Sonarr, Radarr, Plex and Twitch.
Values are drawn from the shape of their JSON, so a new source needs no change to the app.

## Features

- **Any source, no app change.** Push JSON over HTTP or WebSocket; a list, a stat, a chart, a switch, a player,
  an agenda, a print or the weather is recognised from its shape. A list row can open a sheet of details.
- **Your coding agents.** [hooked](https://github.com/qjoly/hooked) pushes its sessions: what is working,
  and what waits for you. Tap one for its question, todo progress, last reply, model and cost.
- **Home Assistant.** Entities, weather with a 5-day forecast, light groups switched with one tap, media
  players (Spotify, Cast…) with play, pause, next and previous, and your calendars with a countdown to the
  next event.
- **Pull requests, CI and notifications.** What waits for your review, your own PRs with their checks, the default
  branch of your repositories and your unread notifications, from GitHub.
- **3D printing.** The print under way on a Klipper printer (Fluidd, Mainsail): its thumbnail, progress,
  time left and temperatures.
- **Native charts.** Grafana panels drawn by the app, crisp at any size; long press and drag to read a value.
- **Alerts.** SigNoz alerts that are firing, by cluster and severity.
- **Rain radar.** A small dark map centred on your home, with the last two hours of rain looping over it.
- **Series.** From Sonarr: the episodes coming up, downloads with their progress, what was just added, health
  warnings, missing episodes and free disk space.
- **Twitch.** Your stream's preview, its viewers over time, follows, subs, bits and raids as they happen, and the
  chat with its emotes. The page comes forward when you go live.
- **Pages that rotate.** Compose pages from any source, swipe between them or let them turn; a touch pauses
  the rotation. A page can come forward on its own while a value is on.
- **Night mode.** Full brightness by day; the screen goes off at night while a Home Assistant light is off,
  and comes back when you turn it on.
- **No cloud, no account.** Everything stays on your network, and connector tokens stay on the tablet.

<table>
  <tr>
    <td><img src="assets/today.png" alt="Today page: agenda, weather, a rain radar map, a light switch and a music player"></td>
    <td><img src="assets/code.png" alt="Code page: GitHub notifications, agents, and tiles for reviews and mentions"></td>
  </tr>
  <tr>
    <td><img src="assets/infra.png" alt="Infra page: an alert, the fullest disks, CPU and memory by cluster, a 3D print, and tiles for ArgoCD, restarts, backups, Ceph, certificates and traffic"></td>
    <td><img src="assets/series.png" alt="Series page: episodes coming up, downloads with their progress and a blocked import, recent imports, and tiles for health, missing episodes, downloads and free space"></td>
  </tr>
  <tr>
    <td><img src="assets/movies.png" alt="Movies page: what plays on Plex with direct play or transcode, movies coming out, recent additions, and tiles for streams, bandwidth, downloads, missing movies and the library"></td>
    <td><img src="assets/twitch.png" alt="Twitch page: a live stream's preview and viewer curve, follows, subs and raids, the chat with emotes, and tiles for viewers, followers and subs"></td>
  </tr>
</table>

## Install

There is no release yet: build it from source. You need the Android SDK, [mise](https://mise.jdx.dev) and a
tablet with USB debugging on.

1. Plug the tablet in and check that `adb devices` lists it.
2. Build, install and open the app:

   ```bash
   mise run install
   ```

   The panel shows its address and waits for sources.
3. Optional, for [night mode](#screen): let the app turn the screen off.

   ```bash
   adb shell dpm set-active-admin dev.qjoly.sipboard/dev.qjoly.sipboard.ScreenAdmin
   ```

> [!WARNING]
> The panel has no authentication. Keep it on a network you trust (home LAN, NetBird, Tailscale).

## Quick start

Push a value from any machine on the network, with the tablet's address:

```bash
curl -d '{"value": 21.5, "unit": "°C", "label": "Office"}' http://192.0.2.10:4124/v1/sources/home/state/temperature
```

A page for the `home` source appears with the stat. To see everything Sipboard can draw, run the demo; <kbd>Ctrl</kbd>+<kbd>C</kbd>
puts the panel back as it was:

```bash
mise run demo
```

### Pages

A page places values from any source in columns that reach the bottom of the screen: a chart grows,
a list shows as many rows as fit, or else the last card stretches. `"span": "tile"` puts a widget in a row of
small tiles under the columns: a number, or one dot per list item with a count by status. `"span": "full"` takes a
whole row and keeps cards at their own height. `"column": 1` pins a widget to the first column.
`"focusWhen": {"source": "twitch", "key": "live"}` brings a page forward while that value is on.
Pages come first, then one page per source (`"sourcePages": false` hides those).

```bash
curl -X PUT http://192.0.2.10:4124/v1/pages -d '[{"id": "today", "title": "Today", "columns": 2, "widgets": [
  {"source": "hooked-laptop", "key": "sessions", "title": "Agents"},
  {"source": "homeassistant", "key": "weather", "title": "Weather"},
  {"source": "homeassistant", "key": "living"}
]}]'
```

### Screen

| Setting | Does |
|---|---|
| `rotate`, `rotateSeconds` | Turns the pages; also the **Auto** pill at the bottom right |
| `brightness` | Held while the panel is shown, from `0` to `1`; `null` leaves it to the system |
| `screenOff` | `{"entity", "from", "until", "idleSeconds"}`: screen off in that window while the entity is off |

```bash
curl -X PUT http://192.0.2.10:4124/v1/settings -d '{"screenOff": {"entity": "light.office", "from": "20:00", "until": "07:00"}}'
```

## Connectors

The panel dials these itself. Each is set once with `PUT /v1/connectors/{name}`; the token is kept on the
tablet and never sent back (`GET` returns the config without it, `PATCH` changes fields without resending it).

| Connector | Publishes | Token |
|---|---|---|
| `homeassistant` | Entities labelled `panel`, `weather`, one switch per `toggles` group, buttons per `actions` group, a player per `media` entry, events per `agenda` entry | Long-lived access token |
| `grafana` | One value per `charts` entry: a panel link, a raw `expr`, or a raw `sql` on a `datasource`. A stat or gauge panel gives a number coloured by its value mappings, a table a list; `shape` (`chart`, `stat`, `list`) forces one. SQL columns named `title`, `subtitle`, `status` or `needsYou` become list fields, and a `status` column colours a stat. `label` captions a stat, `empty` is what an empty list says | Service account, Viewer role |
| `signoz` | `alerts`: firing, unsilenced alerts with their cluster | API key, Viewer role |
| `github` | `reviews` (waiting for your review), `pulls` (yours, with CI), `ci` (default branch of `repos`, or your latest pushed), `notifications` (unread, with `notificationsToken`; `notificationsIgnore` drops repositories), `mentions` (those that mention or assign you) | Fine-grained token, read-only: contents, pull requests, commit statuses; it sees one owner's repositories. Notifications need a classic token with the `notifications` scope as `notificationsToken` |
| `moonraker` | `print`: state, file, thumbnail, progress, time left, temperatures. `url` is Moonraker's, or Fluidd's / Mainsail's | `apiKey` only if Moonraker asks for one |
| `plex` | `playing` (who watches what, with progress and direct play or transcode), `streams`, `bandwidth`, `newMovies`, `newEpisodes`, `movies`, `shows`. `server` picks a server by name | None to set: the `playing` card shows a code to enter at plex.tv/link, and the tablet keeps the token |
| `radar` | `map`: RainViewer's last two hours of rain over Esri's dark map, centred on `lat`/`lon`; `zoom` (11) and `scale` (1.5) set how close and how large | None |
| `radarr` | `upcoming` (cinema, digital and physical releases of the next `days`), `queue`, `recent`, `health`, `missing`, `disk`, as for `sonarr` | Same as `sonarr` |
| `sonarr` | `upcoming` (episodes of the next `days`), `queue` (downloads, a season pack as one, with progress and import problems), `recent` (imports), `health` (warnings and errors), `missing` (aired, not downloaded), `disk` (free space of the fullest root folder) | API key (Settings → General). Behind an auth proxy such as authentik, `proxyUser` and `proxyPassword` go out as Basic auth: an authentik service account and its app password, with *Intercept header authentication* on in the proxy provider. If the application has policy bindings, bind the service account too |
| `twitch` | `chat` of `channel`, read anonymously. With `clientId`: `stream` (preview, title, viewers over time), `live`, `viewers`, `followers`, `subs` and `events` (follows, subs, gifts, bits, raids) | None for the chat. For the rest, the `clientId` of a Public app from [dev.twitch.tv](https://dev.twitch.tv/console/apps): the `stream` card then shows a code to enter at twitch.tv/activate, signed in as the channel. The tablet keeps and renews the tokens |

```bash
curl -X PUT http://192.0.2.10:4124/v1/connectors/homeassistant -d '{
  "url": "https://home.example.com", "token": "<token>", "weather": "weather.home",
  "toggles": {"living": {"label": "Living room", "entities": ["light.kitchen", "light.office"]}},
  "media": {"music": "media_player.spotify"},
  "agenda": {"agenda": {"calendars": ["calendar.work", "calendar.family"], "days": 7, "max": 5}}
}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/grafana -d '{
  "url": "https://grafana.example.com", "token": "<token>",
  "charts": [
    {"id": "cpu", "panel": "https://grafana.example.com/d/<uid>/<slug>?viewPanel=2", "range": "6h"},
    {"id": "pods", "datasource": "<uid>", "shape": "stat", "label": "pods not running", "sql": "SELECT count() AS value FROM ..."}
  ]
}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/signoz -d '{"url": "https://signoz.example.com", "token": "<api key>"}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/github -d '{"token": "<token>", "repos": ["you/api", "you/web"]}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/moonraker -d '{"url": "http://fluidd.local"}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/plex -d '{}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/radar -d '{"lat": 48.8566, "lon": 2.3522}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/radarr -d '{"url": "https://radarr.example.com", "apiKey": "<api key>"}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/sonarr -d '{"url": "https://sonarr.example.com", "apiKey": "<api key>"}'
curl -X PUT http://192.0.2.10:4124/v1/connectors/twitch -d '{"channel": "yourchannel", "clientId": "<client id>"}'
```

### hooked

Turn on **Desk panel** in hooked's Settings → Extensions and enter the tablet's address: hooked dials the
panel and pushes its sessions as `sessions`.

## Write your own source

A source is anything that sends JSON. HTTP for one-off values, WebSocket for live ones and for taps sent
back. The shapes, messages and endpoints are in [docs/protocol.md](docs/protocol.md); building and testing
on a tablet in [DEVELOPMENT.md](DEVELOPMENT.md).

## License

[MIT](LICENSE)
