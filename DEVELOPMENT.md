# Development

Kotlin and Jetpack Compose; a Ktor server on port 4124 inside a foreground service; OkHttp for the
connectors. Java comes from mise (`temurin-21`), the Android SDK from `ANDROID_HOME`.

| Task | Does |
|---|---|
| `mise run install` | Build the debug APK, install it with `adb` and open it |
| `mise run demo` | Push demo sources and pages through `adb forward`; <kbd>Ctrl</kbd>+<kbd>C</kbd> restores the panel |
| `mise x -- ./gradlew assembleDebug` | Build only |

## Layout

| Path | What |
|---|---|
| `Protocol.kt`, `PanelServer.kt` | Messages and the HTTP / WebSocket server |
| `PanelState.kt` | Sources, their state and the tap handlers |
| `Pages.kt`, `PanelSettings.kt` | Composed pages and settings, kept in shared preferences |
| `ScreenSleep.kt` | Brightness and the night rule, run from the service |
| `connectors/` | Home Assistant, Grafana, SigNoz: one `Kind` in `Connectors.kt` each |
| `ui/Values.kt` | Picks a widget from a value's shape |

## Testing on a tablet

```bash
adb forward tcp:4124 tcp:4124
curl -s 127.0.0.1:4124/v1/sources
adb exec-out screencap -p > screen.png
```

A connector token goes in with `PUT /v1/connectors/{name}` and lives only in the app's preferences: never
put one in this repository.
