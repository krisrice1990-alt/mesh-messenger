#!/bin/bash
# Mesh Messenger v1.27 manual build: no Gradle, no external dependencies.
# aapt2 (resources) -> javac (against android.jar) -> d8 -> zipalign -> apksigner
set -euo pipefail
cd "$(dirname "$0")"
if [ -f ~/Android/env.sh ]; then
  source ~/Android/env.sh
fi
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT=build
rm -rf "$OUT"
mkdir -p "$OUT/res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$OUT/gen" --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 28 --version-name 1.27 "$OUT/res.zip"

find app/src/main/java "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 17 -target 17 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')
cd "$OUT/dex" && zip -q ../unsigned.apk classes.dex && cd ../..
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

# Signing: generates a local keystore on first build. Never commit it.
if [ ! -f mesh-messenger.keystore ]; then
  PW=$(head -c 24 /dev/urandom | base64 | tr -d '/+=')
  printf 'storePassword=%s\nkeyAlias=mesh-messenger\nkeyPassword=%s\n' "$PW" "$PW" > signing.properties
  chmod 600 signing.properties
  keytool -genkeypair -keystore mesh-messenger.keystore -alias mesh-messenger \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$PW" -keypass "$PW" -dname "CN=Mesh Messenger"
fi
STORE_PW=$(grep '^storePassword=' signing.properties | cut -d= -f2-)
KEY_PW=$(grep '^keyPassword=' signing.properties | cut -d= -f2-)
"$BT/apksigner" sign --ks mesh-messenger.keystore --ks-key-alias mesh-messenger \
  --ks-pass "pass:$STORE_PW" --key-pass "pass:$KEY_PW" \
  --out MeshMessenger-LockedGroups-v1.27.apk "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose MeshMessenger-LockedGroups-v1.27.apk
"$BT/aapt2" dump badging MeshMessenger-LockedGroups-v1.27.apk | sed -n "1,25p"
sha256sum MeshMessenger-LockedGroups-v1.27.apk
ls -lh MeshMessenger-LockedGroups-v1.27.apk
