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

## Make a release

1. Raise `versionCode` and `versionName` in `android/AndroidManifest.xml`.
2. Run `android/build.sh` with the original `signing.p12` and `signing-password.txt`
   in `android/`. They are never committed. Another key cannot update installed apps.
3. Set the same version in `release/version.txt`, edit `release/notes.md` and push
   to `main`. The workflow publishes the release.

Prices come from Upstox for personal use. No market data is stored in this repo, and
Upstox does not allow showing its data to other people.
