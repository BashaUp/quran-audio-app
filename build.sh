#!/bin/bash
# Build «القرآن الكريم» (Quran Audio) Android app from the command line.
#
# Requirements:
#   - JDK 17 (JAVA_HOME set, or java/javac on PATH)
#   - Android SDK with build-tools 34.0.0 and platform android-34
#     (ANDROID_HOME or ANDROID_SDK_ROOT set)
#   - Mushaf page images in app/assets/mushaf/ (001.webp .. 604.webp),
#     generated from the official King Fahd Complex digital mushaf;
#     they are not committed to git because of their size. See README.
#
# Signing (optional): set these environment variables to sign the APK
# with your own key. Never commit a keystore or passwords to git.
#   KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
# Without them, the script produces an unsigned APK at build/aligned.apk.
set -e
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
if [ -z "$SDK" ]; then
  echo "Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK path." >&2
  exit 1
fi
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"
VERSION_CODE="${VERSION_CODE:-12}"

rm -rf build && mkdir -p build/compiled build/classes build/dex build/gen
"$BT/aapt2" compile --dir app/res -o build/compiled/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$AJAR" --manifest app/AndroidManifest.xml \
  -A app/assets --java build/gen \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name 1.0 build/compiled/res.zip
javac -encoding UTF-8 -source 17 -target 17 -cp "$AJAR" -d build/classes \
  $(find app/src build/gen -name '*.java')
"$BT/d8" --lib "$AJAR" --min-api 24 --output build/dex \
  $(find build/classes -name '*.class')
(cd build && zip -q -j unsigned.apk dex/classes.dex)
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk

if [ -n "$KEYSTORE_PATH" ]; then
  "$BT/apksigner" sign --ks "$KEYSTORE_PATH" \
    --ks-pass "pass:$KEYSTORE_PASSWORD" \
    --ks-key-alias "${KEY_ALIAS:-quran}" \
    --key-pass "pass:${KEY_PASSWORD:-$KEYSTORE_PASSWORD}" \
    --out build/quran-app.apk build/aligned.apk
  "$BT/apksigner" verify --verbose --print-certs build/quran-app.apk
  ls -la build/quran-app.apk
  sha256sum build/quran-app.apk
else
  echo "No KEYSTORE_PATH set: unsigned APK at build/aligned.apk"
  echo "Sign it with your own key before installing/distributing."
fi
