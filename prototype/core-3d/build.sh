#!/usr/bin/env bash
# Tests the 3D core and builds its review APK (#26). Separate package from AdShield; the APK is signed with
# a throwaway key. Reuses UiPalette and CoreStaticView from the app sources.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$HERE/../../src/com/waydefu/adshield"
OUT="$HERE/build"
SDK="${ANDROID_HOME:?set ANDROID_HOME}"
JAR="$(ls -1 "$SDK"/platforms/android-*/android.jar | sort -V | tail -n 1)"
[[ -f "$SDK/platforms/android-34/android.jar" ]] && JAR="$SDK/platforms/android-34/android.jar"
BT="$(ls -1d "$SDK"/build-tools/* | sort -V | tail -n 1)"
KEYS="$(mktemp -d)"
trap 'rm -rf -- "$KEYS"' EXIT

mkdir -p "$OUT"
find "$OUT" -mindepth 1 -delete
mkdir -p "$OUT/classes" "$OUT/tests" "$OUT/assets"

# the shipped shader: comments and indentation removed
sed -E 's://.*$::; s/^[[:space:]]+//; s/[[:space:]]+$//; /^$/d' "$HERE/shader/core3d.frag" > "$OUT/assets/core3d.frag"

javac -source 11 -target 11 -Xlint:-options -classpath "$JAR" -d "$OUT/classes" \
    "$HERE"/src/com/waydefu/adshield/*.java "$HERE"/app/com/waydefu/adshield/*.java \
    "$APP/UiPalette.java" "$APP/CoreStaticView.java"
javac -source 11 -target 11 -Xlint:-options -classpath "$OUT/classes" -d "$OUT/tests" "$HERE/test/Core3dMotionTest.java"
java -cp "$OUT/tests:$OUT/classes" com.waydefu.adshield.Core3dMotionTest
java -cp "$OUT/tests:$OUT/classes" com.waydefu.adshield.Core3dMotionTest dump | node "$HERE/test/parity.mjs"

"$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" --manifest "$HERE/AndroidManifest.xml" -A "$OUT/assets" \
    --min-sdk-version 26 --target-sdk-version 34
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$JAR" --output "$OUT" \
    $(find "$OUT/classes" -name '*.class')
(cd "$OUT" && zip -q -9 base.apk classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"

PASS="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
export PASS
keytool -genkeypair -keystore "$KEYS/k" -storepass:env PASS -keypass:env PASS -alias k -keyalg RSA -keysize 2048 \
    -validity 30 -dname "CN=AdShield 3D core prototype" >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KEYS/k" --ks-key-alias k --ks-pass env:PASS --key-pass env:PASS \
    --out "$OUT/adshield-core3d-prototype.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$OUT/adshield-core3d-prototype.apk"

echo "== Size =="
stat -c '%n %s B' "$OUT/adshield-core3d-prototype.apk" "$OUT/classes.dex" "$OUT/assets/core3d.frag" | sed "s|$OUT/||"
echo "core3d.frag deflated $(gzip -9 -c "$OUT/assets/core3d.frag" | wc -c) B"
