#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="$ROOT_DIR/build"

# Locate Android SDK root
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_ROOT" && -d "/root/android-sdk" ]]; then
    SDK_ROOT="/root/android-sdk"
fi
if [[ -z "$SDK_ROOT" || ! -d "$SDK_ROOT" ]]; then
    echo "ERROR: Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." >&2
    exit 1
fi

# Pick android.jar (prefer API 34, fallback to highest available >= 34)
ANDROID_JAR=""
if [[ -f "$SDK_ROOT/platforms/android-34/android.jar" ]]; then
    ANDROID_JAR="$SDK_ROOT/platforms/android-34/android.jar"
else
    ANDROID_JAR="$(ls -1 "$SDK_ROOT"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [[ -z "$ANDROID_JAR" || ! -f "$ANDROID_JAR" ]]; then
    echo "ERROR: android.jar not found under $SDK_ROOT/platforms/" >&2
    exit 1
fi

# Pick newest build-tools dir
BT_DIR="$(ls -1d "$SDK_ROOT"/build-tools/* 2>/dev/null | sort -V | tail -n 1 || true)"

# Pick native-runnable tools (supports x86_64 CI and ARM64 Android/PRoot)
pick_tool() {
    local name="$1"
    shift
    for candidate in "$@"; do
        if [[ -n "$candidate" && -x "$candidate" ]]; then
            if [[ "$name" == "zipalign" ]]; then
                if ("$candidate" 2>&1 || true) | grep -qi "Zip alignment"; then
                    echo "$candidate"
                    return 0
                fi
            elif "$candidate" --version >/dev/null 2>&1 || "$candidate" version >/dev/null 2>&1; then
                echo "$candidate"
                return 0
            fi
        fi
    done
    if command -v "$name" >/dev/null 2>&1; then
        command -v "$name"
        return 0
    fi
    return 1
}

AAPT2="$(pick_tool aapt2 "/usr/bin/aapt2" "${BT_DIR:+$BT_DIR/aapt2}")"
ZIPALIGN="$(pick_tool zipalign "${BT_DIR:+$BT_DIR/zipalign}" "/data/data/com.termux/files/usr/bin/zipalign" "/usr/bin/zipalign")"
APKSIGNER="$(pick_tool apksigner "/usr/bin/apksigner" "${BT_DIR:+$BT_DIR/apksigner}")"

D8_JAR=""
if [[ -n "$BT_DIR" && -f "$BT_DIR/lib/d8.jar" ]]; then
    D8_JAR="$BT_DIR/lib/d8.jar"
else
    D8_JAR="$(find "$SDK_ROOT/build-tools" -maxdepth 3 -name 'd8.jar' 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [[ -z "$D8_JAR" || ! -f "$D8_JAR" ]]; then
    echo "ERROR: d8.jar not found under $SDK_ROOT/build-tools/" >&2
    exit 1
fi

KEYSTORE="${KEYSTORE_PATH:-$BUILD_DIR/debug.keystore}"
KEY_ALIAS="${KEY_ALIAS:-adshield}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"
KEY_PASS="${KEY_PASS:-android}"
APK_OUTPUT="${APK_OUTPUT:-$BUILD_DIR/adshield-release.apk}"

echo "Toolchain:"
echo "  ANDROID_JAR = $ANDROID_JAR"
echo "  AAPT2       = $AAPT2"
echo "  D8_JAR      = $D8_JAR"
echo "  ZIPALIGN    = $ZIPALIGN"
echo "  APKSIGNER   = $APKSIGNER"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/res_compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/test_classes"

echo "[1/7] Compiling Android resources with aapt2..."
"$AAPT2" compile --dir "$ROOT_DIR/res" -o "$BUILD_DIR/res_compiled/resources.zip"

echo "[2/7] Linking resources and generating R.java..."
"$AAPT2" link \
    -o "$BUILD_DIR/unaligned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$ROOT_DIR/AndroidManifest.xml" \
    --java "$BUILD_DIR/gen" \
    --min-sdk-version 26 \
    --target-sdk-version 34 \
    "$BUILD_DIR/res_compiled/resources.zip"

echo "[3/7] Compiling Java sources..."
javac -source 11 -target 11 \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes" \
    $(find "$BUILD_DIR/gen" "$ROOT_DIR/src" -name '*.java')

echo "[4/7] Running JVM unit tests and rule match benchmark..."
javac -source 11 -target 11 \
    -classpath "$BUILD_DIR/classes:$ANDROID_JAR" \
    -d "$BUILD_DIR/test_classes" \
    "$ROOT_DIR/test/DnsPacketTest.java" \
    "$ROOT_DIR/test/DnsCoreW4Test.java" \
    "$ROOT_DIR/test/BlocklistTest.java" \
    "$ROOT_DIR/test/StatsStoreTest.java" \
    "$ROOT_DIR/test/StatsChartTest.java" \
    "$ROOT_DIR/test/PrivacyUpstreamW5Test.java" \
    "$ROOT_DIR/test/DnsSecurityCacheW55Test.java" \
    "$ROOT_DIR/test/DnsRaceCompatW55Test.java" \
    "$ROOT_DIR/test/RuleMatchBenchmark.java"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsPacketTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsCoreW4Test
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" BlocklistTest "$ROOT_DIR/res/raw/blocklist.txt"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" StatsStoreTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" StatsChartTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" PrivacyUpstreamW5Test "$ROOT_DIR/res/raw/blocklist.txt"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsSecurityCacheW55Test
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsRaceCompatW55Test
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" RuleMatchBenchmark "$ROOT_DIR/res/raw/blocklist.txt"

echo "[5/7] Converting bytecode to DEX with d8 (--release)..."
java -cp "$D8_JAR" com.android.tools.r8.D8 \
    --release \
    --min-api 26 \
    --lib "$ANDROID_JAR" \
    --output "$BUILD_DIR/dex" \
    $(find "$BUILD_DIR/classes" -name '*.class')

echo "[6/7] Packaging and zipaligning APK..."
cp "$BUILD_DIR/dex/classes.dex" "$BUILD_DIR/classes.dex"
(cd "$BUILD_DIR" && zip -q -9 -u unaligned.apk classes.dex)
"$ZIPALIGN" -f -p 4 "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"

echo "[7/7] Signing and verifying APK..."
if [[ ! -f "$KEYSTORE" ]]; then
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" \
        -storepass "$KEYSTORE_PASS" \
        -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=AdShield,OU=OpenSource,O=Waydefu,L=Taipei,ST=TW,C=TW" >/dev/null 2>&1
fi

"$APKSIGNER" sign \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEYSTORE_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --out "$APK_OUTPUT" \
    "$BUILD_DIR/aligned.apk"

chmod 644 "$APK_OUTPUT"
"$APKSIGNER" verify --verbose "$APK_OUTPUT" | grep -E "Verifies|Verified using"
ls -lh "$APK_OUTPUT"
echo "BUILD_SUCCESS: $APK_OUTPUT"
