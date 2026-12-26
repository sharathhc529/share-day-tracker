#!/bin/sh
# Builds ShareDayTracker.apk. On Ubuntu or Debian first run:
#   sudo apt install openjdk-21-jdk-headless aapt apksigner zipalign dalvik-exchange libandroid-23-java
set -e
cd "$(dirname "$0")"
JAR=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
rm -rf build && mkdir -p build/classes
mkdir -p build/gen
aapt package -f -m -J build/gen -0 arsc -M AndroidManifest.xml -S res -A assets -I "$JAR" -F build/app.apk
javac -nowarn --release 8 -cp "$JAR" -d build/classes src/app/sharedaytracker/*.java build/gen/app/sharedaytracker/R.java
dalvik-exchange --dex --min-sdk-version=26 --output=build/classes.dex build/classes
(cd build && aapt add app.apk classes.dex >/dev/null)
zipalign -f 4 build/app.apk build/aligned.apk
zipalign -c 4 build/aligned.apk
# signing.p12 must stay the same, or the phone refuses the update.
if [ ! -f signing.p12 ]; then
  head -c 24 /dev/urandom | base64 | tr -d '/+=' > signing-password.txt
  keytool -genkeypair -keystore signing.p12 -storetype PKCS12 -storepass "$(cat signing-password.txt)" -alias app -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Share day tracker"
fi
apksigner sign --ks signing.p12 --ks-pass file:signing-password.txt --min-sdk-version 26 --out ShareDayTracker.apk build/aligned.apk
apksigner verify --min-sdk-version 26 --verbose ShareDayTracker.apk | head -4
rm -f ShareDayTracker.apk.idsig
mkdir -p ../release && mv ShareDayTracker.apk ../release/
