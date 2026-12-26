# Share day tracker

Follows NSE shares through the trading day: candles with Bollinger Bands, SuperTrend
and RSI, up / neutral / down signals, your own log and a day report. It only reads
prices. It cannot place orders, and the signals are not advice.

**Android:** download `ShareDayTracker.apk` from the
[latest release](https://github.com/sharathhc529/share-day-tracker/releases/latest).
After that, the app offers new versions itself.

| Folder | What it is |
|---|---|
| `android/` | The Android app. `build.sh` builds and signs it |
| `server/` | The same app as a Go web server for a computer |
| `release/` | The signed APK, version and notes for the next release |

## Home screen widgets

`Widget.java` draws them, `WidgetSetup.java` is the setup screen, `WidgetJob.java` refreshes
them about every 15 minutes in market hours. `Signals.java` repeats the signal rules from
`build()` in `index.html`: change both together.

## Google sign-in

Android checks who is asking by the app's package name and signing certificate, so
no key or client ID is in the code. In Google Cloud, create one OAuth client:

- Type: Android
- Package name: `app.sharedaytracker`
- SHA-1: `B0:AA:EB:0F:31:2D:CD:9F:5A:13:6E:2C:79:0A:E5:A7:CD:CA:93:17`

The app asks only for the email address. It is encrypted on the phone and sent nowhere
else. Sign-in and the lock protect the app on that phone; there is no online account.

## Make a release

1. Raise `versionCode` and `versionName` in `android/AndroidManifest.xml`.
2. Run `android/build.sh` with the original `signing.p12` and `signing-password.txt`
   in `android/`. They are never committed. Another key cannot update installed apps.
3. Set the same version in `release/version.txt`, edit `release/notes.md` and push
   to `main`. The workflow publishes the release.

Prices come from Upstox for personal use. No market data is stored in this repo, and
Upstox does not allow showing its data to other people.
