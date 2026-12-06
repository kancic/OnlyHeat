# OnlyHeat

[![Release](https://github.com/kancic/OnlyHeat/actions/workflows/release.yml/badge.svg)](https://github.com/kancic/OnlyHeat/actions/workflows/release.yml)

An unofficial client for **TTO Thermotechnik "TTO Advance"** underfloor heating controllers, built with Kotlin
Multiplatform and Compose Multiplatform for Android, iOS and macOS/desktop.

It talks to the controller two ways: through the vendor cloud (`api.smart-heating.co`), or directly on the home
network via the controller's local dashboard, so it keeps working when the cloud is slow or down.

## Features

- Rooms at a glance with current and target temperatures, outside weather, and animated room states
- Set temperatures, plus Away / I'm back for the whole home
- History charts with outside temperature
- Local access: finds the controller on your Wi-Fi and logs in with its API PIN
- Background alerts for rooms that heat slowly, overheat, or have heating and AC running at the same time
- Gree / Sinclair air conditioner control on the home network, including setting up the Wi-Fi of a reset unit, and away
  from home through a Gree+ / EWPE Smart account (Android and desktop)
- Home-screen widget (Android), notices when the controller's firmware updates
- English and Croatian

## Architecture

All app code, UI included, is shared Kotlin in `shared/commonMain`; the platform folders only add what a platform
does differently (Wi-Fi scanning, local network discovery, storage, AES).

```
Compose screens  ──▶  ViewModels  ──▶  Repositories  ──▶  HeatApi        TTO cloud (HTTPS)
(feature/, ui/)       state, logic     (data/, ac/, tv/)       LocalApi       controller's own dashboard (LAN, HTML)
                                                          Gree           AC over UDP/7000 (AES)
                                                          GreeCloud      Gree+ account (HTTPS + MQTT)
```

- **UI → ViewModel → Repository.** Screens render state and forward events. ViewModels hold screen state across
  configuration changes and talk only to repositories (`HeatRepository`, `ControllerRepository`, `AcRepository`),
  which own the API clients and the state saved on the device (session, away, boosts, notices, AC pairings): only they touch `Settings`, and each part clears its own keys on logout. [Koin](https://insert-koin.io) wires it together ([`Di.kt`](shared/src/commonMain/kotlin/ancic/karim/onlyheat/Di.kt)),
  and a test checks that every binding resolves.
- **Platforms plug in at two points.** What needs a screen (permission prompts, the status bar, the wallpaper
  colours) is a parameter of `App()`; what a platform does outside any screen (notifications, boost wake-ups, app
  updates) is a `PlatformHooks` given once to `initKoin()`. Writes that must outlive a screen run in the login
  session's scope, cancelled at logout.
- **Two ways to the controller.** The cloud is the default; the local dashboard is found on the Wi-Fi (the saved
  address, the controller's hotspot, or a scan of the subnet) and used for what the cloud can't do (schedule,
  restart, firmware auto-update). Its HTML is scraped, so each firmware version's markup is documented in `docs/`
  and pinned by tests built from real captures.
- **Gree ACs** are controlled directly over UDP, with the protocol's AES encryption reimplemented per platform
  (`jvmCommonMain` for Android and desktop, CommonCrypto on iOS). One shared socket serves all requests.
- **Background work** (Android): a WorkManager job checks rooms and sends alerts, and the home-screen widget is
  built with Glance. Week and month history is kept in a Room database on the device, filled from the cloud's readings.
- **Coroutines throughout.** A small `attempt {}` helper is `runCatching` that never swallows cancellation.

## Building

Requires JDK 17+ and Android Studio (or just Gradle for Android and desktop).

| Target  | Command |
|---------|---------|
| Android | `./gradlew :app:installDebug` (minSdk 30) |
| Desktop | `./gradlew :shared:run`, or `./gradlew :shared:packageDmg` for a macOS `.dmg` |
| iOS     | `cd iosApp && xcodegen && open OnlyHeat.xcodeproj`, then run from Xcode (iOS 16+, needs [XcodeGen](https://github.com/yonaskolb/XcodeGen)) |
| Tests   | `./gradlew :shared:desktopTest` |

## Releasing

Push a tag (`git tag v1.2.0 && git push origin v1.2.0`). [`release.yml`](.github/workflows/release.yml) runs the tests, builds a
signed APK and a `.dmg` and publishes a GitHub release. Release builds check for it on launch (Android also in the
background worker) and offer to install it; Android 12+ updates without asking after the first self-install.
Signing needs the `KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` secrets; locally, `onlyheat.keystore` and
`onlyheat.keystorePassword` in `~/.gradle/gradle.properties`.

## Project layout

- `shared/` – all app code and UI (`commonMain`), with platform bits in `androidMain`, `iosMain`, `desktopMain`
  - `data/` – cloud and local-dashboard API clients, controller discovery
  - `ac/` – Gree / Sinclair AC protocol and repository
  - `tv/` – Sony Bravia TV client
  - `feature/` – screens and their ViewModels, one package per feature (`ac/` and `tv/` hold the AC and TV cards)
  - `ui/` – shared components and theme
- `app/` – Android application shell
- `iosApp/` – iOS host app (XcodeGen `project.yml`)
- `docs/` – write-ups of the reverse-engineered APIs, one file per firmware / app version:
  - [`dashboard-api-1.0.7.0.8.md`](docs/dashboard-api-1.0.7.0.8.md), [`dashboard-api-1.0.9.2.0.md`](docs/dashboard-api-1.0.9.2.0.md) – the controller's local web dashboard
  - [`cloud-api-1.0.3.md`](docs/cloud-api-1.0.3.md) – the cloud API used by the official TTO Advance app 1.0.3
  - [`gree-cloud-api-1.27.3.3.md`](docs/gree-cloud-api-1.27.3.3.md) – the Gree+ / EWPE Smart cloud (account, MQTT and gateway) as of Gree+ 1.27.3.3
  - [`gree-lan-1.27.3.3.md`](docs/gree-lan-1.27.3.3.md) – the Gree UDP/7000 LAN protocol, and how Gree+ 1.27.3.3 uses it

The raw captures the docs refer to (`docs/*-snapshot-*/`) are vendor code and are kept out of the repository.

## Disclaimer

OnlyHeat is a personal project and is not affiliated with or endorsed by TTO Thermotechnik, Gree or Sinclair.
The APIs it uses are undocumented and can change with any firmware or app update. Use at your own risk.

## License

[MIT](LICENSE)
