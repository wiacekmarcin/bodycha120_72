#!/usr/bin/env bash
# Budowanie APK "Ekran na tablety" bez Gradle: aapt2 (zasoby, manifest), javac, d8,
# zipalign, apksigner (klucz kiosków). Uruchamiać w WSL: ./build.sh
# Wynik: bin/ekran-na-tablety-<wersja>.apk
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
VERSION_NAME=${VERSION_NAME:-1.0}
VERSION_CODE=${VERSION_CODE:-1}
SDK=${SDK:-$HOME/.buildozer/android/platform/android-sdk}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
JAR=$SDK/platforms/android-34/android.jar
KEYSTORE=${KEYSTORE:-$HOME/.android/hakiosk-release.keystore}
PASS=$(cat "${PASSFILE:-$HOME/.android/hakiosk-release.haslo}")
B=build
rm -rf "$B" && mkdir -p "$B/classes" "$B/dex" bin

# ikona aplikacji: telewizor z Twemoji (CC-BY 4.0), pobierana raz
ICON=res/drawable/ic_ekran.png
if [ ! -f "$ICON" ]; then
  mkdir -p res/drawable
  curl -fsSL https://cdn.jsdelivr.net/gh/jdecked/twemoji@15.1.0/assets/svg/1f4fa.svg -o /tmp/ekran_tv.svg
  rsvg-convert -w 192 -h 192 /tmp/ekran_tv.svg -o "$ICON"
  rm -f /tmp/ekran_tv.svg
fi

"$BT/aapt2" compile --dir res -o "$B/res.zip"
"$BT/aapt2" link -o "$B/app.unaligned.apk" -I "$JAR" --manifest AndroidManifest.xml \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" "$B/res.zip"
# klasy Javy z JDK (--release 8, z LambdaMetafactory), Android z android.jar; lambdy przerabia d8
javac -encoding UTF-8 --release 8 -classpath "$JAR" -Xlint:-options \
  -d "$B/classes" $(find src -name '*.java')
"$BT/d8" --release --min-api 29 --lib "$JAR" --output "$B/dex" $(find "$B/classes" -name '*.class')
(cd "$B/dex" && zip -q -j ../app.unaligned.apk classes.dex)
"$BT/zipalign" -f 4 "$B/app.unaligned.apk" "$B/app.aligned.apk"
OUT=bin/ekran-na-tablety-$VERSION_NAME.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-key-alias hakiosk --ks-pass "pass:$PASS" \
  --key-pass "pass:$PASS" --out "$OUT" "$B/app.aligned.apk"
"$BT/apksigner" verify "$OUT"
echo "APK_OK $OUT ($(du -h "$OUT" | cut -f1))"
