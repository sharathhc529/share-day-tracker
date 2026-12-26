# Share day tracker for Android

`../release/ShareDayTracker.apk` is ready to install on Android 8 or newer. It reads prices
straight from Upstox, needs no server and has no order code.

- `assets/index.html` the screens
- `assets/phone.js` reads prices and builds the day
- `src/` the Android part: files, internet requests, token storage
- `build.sh` builds the APK again
- `../README.md` how to make a release

Before building an update, raise `versionCode` in `AndroidManifest.xml`.

`signing.p12` and `signing-password.txt` prove an update comes from you. Keep both,
and never share them or commit them to GitHub (`.gitignore` already leaves them out).
Without them, an update means uninstalling the app, which deletes your log.

Upstox does not allow showing its market data to other people, so keep the app for
your own use.
