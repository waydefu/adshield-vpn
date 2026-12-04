#!/usr/bin/env bash
# Builds the standalone OBSIDIAN CORE IV prototype APK (#26). Separate from AdShield's build.sh:
# own package (com.waydefu.obsidiancore.proto), no resources besides the manifest, shaders + timeline as assets.
# Signs with a throwaway key created outside the checkout for this build only (never committed, never reused).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$HERE/build"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$SDK_ROOT" && -d "$SDK_ROOT" ]] || { echo "ERROR: set ANDROID_HOME" >&2; exit 1; }
ANDROID_JAR="$SDK_ROOT/platforms/android-34/android.jar"
[[ -f "$ANDROID_JAR" ]] || ANDROID_JAR="$(ls -1 "$SDK_ROOT"/platforms/android-*/android.jar | sort -V | tail -n 1)"
BT_DIR="$(ls -1d "$SDK_ROOT"/build-tools/* | sort -V | tail -n 1)"
AAPT2="$BT_DIR/aapt2"; ZIPALIGN="$BT_DIR/zipalign"; APKSIGNER="$BT_DIR/apksigner"; D8_JAR="$BT_DIR/lib/d8.jar"
for t in "$ANDROID_JAR" "$AAPT2" "$ZIPALIGN" "$APKSIGNER" "$D8_JAR"; do [[ -e "$t" ]] || { echo "ERROR: missing $t" >&2; exit 1; }; done

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/test_classes" "$OUT/dex"

echo "[1/6] Linking manifest + assets"
"$AAPT2" link -o "$OUT/unaligned.apk" -I "$ANDROID_JAR" --manifest "$HERE/android/AndroidManifest.xml" \
    -A "$HERE/assets" --min-sdk-version 26 --target-sdk-version 34

echo "[2/6] Compiling Java"
javac -source 11 -target 11 -Xlint:-options -classpath "$ANDROID_JAR" -d "$OUT/classes" $(find "$HERE/android/src" -name '*.java')

echo "[3/6] JVM tests (model, camera, Java/JS parity)"
javac -source 11 -target 11 -Xlint:-options -classpath "$OUT/classes" -d "$OUT/test_classes" "$HERE/test/CoreModelTest.java" "$HERE/test/ParityDump.java"
java -cp "$OUT/test_classes:$OUT/classes" com.waydefu.obsidiancore.CoreModelTest "$HERE/assets/timeline.json"
if command -v node >/dev/null 2>&1; then
    java -cp "$OUT/test_classes:$OUT/classes" com.waydefu.obsidiancore.ParityDump "$HERE/assets/timeline.json" \
        | node "$HERE/test/parity.mjs" "$HERE/assets/timeline.json"
else
    echo "parity: SKIPPED (node not found)"
fi

echo "[4/6] DEX (d8 --release)"
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" \
    $(find "$OUT/classes" -name '*.class')

echo "[5/6] Package + align"
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
(cd "$OUT" && zip -q -9 -u unaligned.apk classes.dex)
"$ZIPALIGN" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"

echo "[6/6] Sign with a throwaway key (outside the checkout)"
KEYDIR="$(mktemp -d)"
trap 'rm -rf -- "$KEYDIR"' EXIT
export PROTO_PASS="proto-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
keytool -genkeypair -keystore "$KEYDIR/proto.keystore" -storepass:env PROTO_PASS -keypass:env PROTO_PASS \
    -alias proto -keyalg RSA -keysize 2048 -validity 30 -dname "CN=OBSIDIAN CORE IV prototype" >/dev/null 2>&1
"$APKSIGNER" sign --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
    --ks "$KEYDIR/proto.keystore" --ks-key-alias proto --ks-pass env:PROTO_PASS --key-pass env:PROTO_PASS \
    --out "$OUT/obsidian-core-prototype.apk" "$OUT/aligned.apk"
"$APKSIGNER" verify --print-certs "$OUT/obsidian-core-prototype.apk" | sed -n '1,3p'
rm -f "$OUT/obsidian-core-prototype.apk.idsig"

echo
echo "== Resource measurement =="
apk_size=$(stat -c %s "$OUT/obsidian-core-prototype.apk")
dex_size=$(stat -c %s "$OUT/classes.dex")
echo "APK (signed):            $apk_size B"
echo "classes.dex:             $dex_size B (uncompressed)"
unzip -v "$OUT/obsidian-core-prototype.apk" | awk 'NR>3 && $8 ~ /^(assets\/|classes.dex|AndroidManifest.xml)/ {printf "  %-34s %7d B stored as %7d B\n", $8, $1, $3; if ($8 ~ /^assets\//) {a+=$1; c+=$3}} END {printf "  assets total               %7d B stored as %7d B\n", a, c}'
"$AAPT2" dump badging "$OUT/obsidian-core-prototype.apk" | sed -n '1p'
