# Erase Station Monitor

Android app for the **Erase Station report server**
(`pmagic_report_server`), which comes with
[Erase Station](https://erasestation.com/). It shows the erase sessions
running on your own network and raises phone notifications when a drive
fails, a session stops reporting, or a session ends, also while the phone
is in a pocket during a long rack erase. Before 1.1 it was called Parted
Magic Erase Monitor.

**Monitoring only.** The app cannot start, stop or change an erase. It
reads. It talks only to the report server you set in it: it has no
account, collects nothing and sends nothing anywhere else.

The source is public so you can check that. Every network call the app
can make is in
`app/src/main/java/com/partedmagic/erasemonitor/Api.kt` (the server's
read API) and `Discovery.kt` (finding the server on the network).

## Requirements

- Android 8.0 (API 26) or newer.
- A computer on your network running the report server, and a phone
  that can reach it: shop Wi-Fi, or your own VPN into that network.
  If the server's web page opens in the phone's browser, the app will
  work.

## What it does

- **Sessions screen.** One row per computer with the same status badges
  as the server's web page (ERASING, VERIFYING, FINALIZING, COMPLETE,
  FAILURES, STALLED, REFUSED, ABORTED, DESTRUCTION) and the drive counts.
  Refreshes every 5 seconds while open.
- **Session detail.** One row per drive (device, model, serial, size,
  method and status). A result other than a pass, such as Erase
  Incomplete or Erase Abandoned, shows in red, by the same rule as the
  server. Tapping one of the session's files (a certificate, a log)
  fetches it and opens it in an app on the phone that shows that kind of
  file.
- **Settings.** The server address, the station token, and the alert
  switches. **Find servers on this network** lists the report servers
  that answer on the network (mDNS, `_erase-report._tcp`) and fills in
  the address of the one you tap; with no address set, the app looks by
  itself and takes the first one.
- **HTTPS.** A server started with `--tls` makes its own certificate.
  Its address then ends with `#PIN`, as the server window shows it for
  stations (`https://HOST#PIN`), and the app accepts that one
  certificate and no other, the way erase does. Servers found on the
  network come with their PIN.
- **Sign-in.** A server with users asks every reader to sign in. The
  app reads with the station token instead (the `pmreport_token=` value
  the server window shows), sent as `X-PM-Token`.
- **Background monitoring.** An optional foreground service polls
  `/api/sessions` every 30 seconds and posts a high-priority
  notification when a drive fails, a session goes STALLED (the
  power-outage tell), or a session ends, worded as the server's own
  alerts. Turning it on alerts for nothing the server already holds;
  after that, only changes alert, and the state is kept, so a restart
  does not replay old alerts. A drive of an Erase Station run that
  passed does not alert, as on the server. While monitoring is on,
  Android shows a small persistent "monitoring" notification; that is
  Android's rule for reliable background work. Android 15 and later let
  this kind of service run about six hours after the app was last
  opened: the app then stops it, says so in a notification, and starts
  it again the next time it is opened.

## Permissions, and why each one is here

Four permissions, no others. `app/src/main/AndroidManifest.xml` is
short enough to read in one sitting.

| Permission | Why |
|---|---|
| `INTERNET` | To reach your report server. Android has no permission that means "local network only," so this is the only permission that exists for the job. What limits it is the code: the app builds every request from the address in Settings and contacts nothing else. Finding a server on the network uses Android's own mDNS service, which needs no permission of its own. |
| `POST_NOTIFICATIONS` | To post the alerts. Denying it leaves the rest of the app working. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` | To keep polling while the app is in the background, which is what the alerts need. Android requires the visible ongoing notification that comes with it. |

Not requested: location, storage, camera, microphone, contacts,
accounts, phone state, or starting at boot.

`res/xml/network_security_config.xml` permits plain HTTP, because report
servers live on a LAN and most speak plain `http://`. That setting
allows unencrypted traffic to the address you choose; it does not let
anything leave your network. A certificate fetched for viewing is kept
in the app's cache until the app is next opened, and shared with the
viewer app read-only through a FileProvider.

## Build from source

Requires JDK 17 and the Android SDK (compile and target SDK 36). Either
open the project in Android Studio and press Run, or from the command
line:

```
./gradlew assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`. To install it on a
phone over USB with `adb`:

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Sideloading any app that did not come from a store makes Android warn
about an unknown developer. That warning is about the distribution
channel, not the contents.

## Verifying a release build

Released APKs are published with a SHA-256 checksum. After downloading,
compare:

```
sha256sum erase-station-monitor-<version>.apk
```

If you would rather trust your own compiler than a checksum, check out
the tag matching the release and run `./gradlew assembleRelease`; that
is the tree the release was built from.

Google Play re-signs apps with its own key, so a copy installed from
Play is not byte-identical to one built here or downloaded from a
release page. That is how Play works for every app on it.

## Design notes

- Kotlin and Jetpack Compose. No networking or serialization
  libraries: `HttpURLConnection` and Android's built-in `org.json` keep
  the dependency surface small, which also keeps this repository easy
  to check.
- The palette mirrors erase and the server's web page: dark navy, the
  `#2A7FFF` accent, and the same status colors.
- Off the network, the app says so and why, rather than spinning.

## License

Apache License 2.0, see [LICENSE](LICENSE).

The license covers the code. It does not grant rights to the licensor's
trademarks: **the names "Erase Station" and "Parted Magic", their logos,
and the app icon and launcher artwork in this repository are not covered
by the Apache License.** Fork it, build it, change it freely, but if you
give out a changed version, give it your own name and your own icon so
nobody mistakes it for Erase Station software.

## Issues

Bug reports and patches for the app are welcome here. Questions about
Erase Station itself, the erase program, or licensing belong on the
[Erase Station support page](https://erasestation.com/support/).
