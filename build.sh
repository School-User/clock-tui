#!/usr/bin/env bash
# Builds clock-tui.apk with the SDK's build-tools (no Gradle needed).
set -euo pipefail

cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
OUT=build

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

javac -source 11 -target 11 -classpath "$PLATFORM" \
      -d "$OUT/classes" $(find app/src -name '*.java')

"$BT/d8" --lib "$PLATFORM" --min-api 29 \
      --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

"$BT/aapt2" link -o "$OUT/base.apk" -I "$PLATFORM" \
      --manifest AndroidManifest.xml

cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT" && zip -qj unsigned.apk dex/classes.dex)

"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KS="${CLOCK_KEYSTORE:-$HOME/.android/clock-tui.keystore}"
if [ ! -f "$KS" ]; then
    mkdir -p "$HOME/.android"
    keytool -genkeypair -keystore "$KS" -alias clocktui \
        -storepass android -keypass android \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=clock.tui,O=TUI,C=US" >/dev/null
fi

"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
      --ks-key-alias clocktui --out "$OUT/clock-tui.apk" "$OUT/aligned.apk"

echo "built: $(pwd)/$OUT/clock-tui.apk"
