#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="$ROOT_DIR/build"
if [[ -e "$BUILD_DIR/debug.keystore" || -L "$BUILD_DIR/debug.keystore" ]]; then
    echo "ERROR: Legacy signing key in build/debug.keystore. Move it outside build/ before rebuilding." >&2
    exit 1
fi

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

DEFAULT_KEYSTORE_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/adshield-vpn"
KEYSTORE_INPUT="${KEYSTORE_PATH:-$DEFAULT_KEYSTORE_DIR/local-signing.keystore}"
KEYSTORE="$(realpath -m -- "$KEYSTORE_INPUT")"
BUILD_PATH="$(realpath -m -- "$BUILD_DIR")"
KEYSTORE_INPUT="$(realpath -ms -- "$KEYSTORE_INPUT")"
if [[ "$KEYSTORE" == "$BUILD_PATH" || "$KEYSTORE" == "$BUILD_PATH/"* ||
      "$KEYSTORE_INPUT" == "$BUILD_DIR" || "$KEYSTORE_INPUT" == "$BUILD_DIR/"* ]]; then
    echo "ERROR: KEYSTORE_PATH must be outside build/." >&2
    exit 1
fi
if [[ -z "${KEYSTORE_PATH:-}" && "$KEYSTORE" == "$(realpath -m -- "$ROOT_DIR")/"* ]]; then
    echo "ERROR: Default signing keystore must be outside the checkout. Set XDG_CONFIG_HOME or KEYSTORE_PATH." >&2
    exit 1
fi
KEY_ALIAS="${KEY_ALIAS:-adshield}"
KEYSTORE_PASS="${KEYSTORE_PASS:-android}"
KEY_PASS="${KEY_PASS:-android}"
export KEYSTORE_PASS KEY_PASS
APK_OUTPUT="${APK_OUTPUT:-$BUILD_DIR/adshield-release.apk}"
if [[ "$(realpath -m -- "$APK_OUTPUT")" == "$KEYSTORE" ]]; then
    echo "ERROR: APK_OUTPUT must not overwrite the signing keystore." >&2
    exit 1
fi
EXPECTED_CERT_SHA256="${EXPECTED_CERT_SHA256:-}"
EXPECTED_CERT_SHA256="${EXPECTED_CERT_SHA256,,}"

if [[ -n "$EXPECTED_CERT_SHA256" && ! "$EXPECTED_CERT_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
    echo "ERROR: EXPECTED_CERT_SHA256 must be a 64-digit SHA-256 fingerprint." >&2
    exit 1
fi
if [[ ! -f "$KEYSTORE" ]]; then
    if [[ -e "$KEYSTORE" || "${REQUIRE_EXISTING_KEYSTORE:-0}" == 1 || -n "$EXPECTED_CERT_SHA256" ]]; then
        echo "ERROR: Existing signing keystore required: $KEYSTORE" >&2
        exit 1
    fi
    (
        umask 077
        mkdir -p -- "$(dirname -- "$KEYSTORE")"
        staging="$(mktemp -d -- "$(dirname -- "$KEYSTORE")/.key.XXXXXXXX")"
        trap 'rm -rf -- "$staging"' EXIT
        keytool -genkeypair \
            -keystore "$staging/local.keystore" \
            -storepass:env KEYSTORE_PASS \
            -keypass:env KEY_PASS \
            -alias "$KEY_ALIAS" \
            -keyalg RSA \
            -keysize 2048 \
            -validity 10000 \
            -dname "CN=AdShield,OU=OpenSource,O=Waydefu,L=Taipei,ST=TW,C=TW"
        chmod 600 -- "$staging/local.keystore"
        # Publish without replacing a key created by another checkout.
        ln -T -- "$staging/local.keystore" "$KEYSTORE" || [[ -f "$KEYSTORE" ]]
    )
fi
if [[ -n "$EXPECTED_CERT_SHA256" ]]; then
    key_cert="$(keytool -exportcert -keystore "$KEYSTORE" -storepass:env KEYSTORE_PASS -alias "$KEY_ALIAS" | sha256sum)"
    if [[ "${key_cert%% *}" != "$EXPECTED_CERT_SHA256" ]]; then
        echo "ERROR: Keystore certificate SHA-256 does not match EXPECTED_CERT_SHA256." >&2
        exit 1
    fi
fi

echo "Toolchain:"
echo "  ANDROID_JAR = $ANDROID_JAR"
echo "  AAPT2       = $AAPT2"
echo "  D8_JAR      = $D8_JAR"
echo "  ZIPALIGN    = $ZIPALIGN"
echo "  APKSIGNER   = $APKSIGNER"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/res_compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/test_classes" "$BUILD_DIR/assets"

echo "[1/7] Compiling Android resources with aapt2..."
"$AAPT2" compile --dir "$ROOT_DIR/res" -o "$BUILD_DIR/res_compiled/resources.zip"

sed -E -f "$ROOT_DIR/shader/minify.sed" "$ROOT_DIR/shader/core3d.frag" > "$BUILD_DIR/assets/core3d.frag"

echo "[2/7] Linking resources and generating R.java..."
"$AAPT2" link \
    -o "$BUILD_DIR/unaligned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$ROOT_DIR/AndroidManifest.xml" \
    --java "$BUILD_DIR/gen" \
    -A "$BUILD_DIR/assets" \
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
    "$ROOT_DIR/test/CoverageTest.java" \
    "$ROOT_DIR/test/RuleStoreTest.java" \
    "$ROOT_DIR/test/StatsStoreTest.java" \
    "$ROOT_DIR/test/StatsChartTest.java" \
    "$ROOT_DIR/test/UiPaletteTest.java" \
    "$ROOT_DIR/test/AppCopyTest.java" \
    "$ROOT_DIR/test/Core3dMotionTest.java" \
    "$ROOT_DIR/test/LegacyPreferencesTest.java" \
    "$ROOT_DIR/test/UserListsTest.java" \
    "$ROOT_DIR/test/PrivacyUpstreamW5Test.java" \
    "$ROOT_DIR/test/DnsSecurityCacheW55Test.java" \
    "$ROOT_DIR/test/DnsRaceCompatW55Test.java" \
    "$ROOT_DIR/test/RuleMatchBenchmark.java"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsPacketTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsCoreW4Test
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" BlocklistTest "$ROOT_DIR/res/raw/blocklist.txt"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" CoverageTest "$ROOT_DIR/rules/coverage" "$ROOT_DIR/res/raw/blocklist.txt"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" com.waydefu.adshield.RuleStoreTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes:$ANDROID_JAR" StatsStoreTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" com.waydefu.adshield.StatsChartTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" com.waydefu.adshield.UiPaletteTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" com.waydefu.adshield.AppCopyTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" com.waydefu.adshield.Core3dMotionTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes:$ANDROID_JAR" com.waydefu.adshield.LegacyPreferencesTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes:$ANDROID_JAR" com.waydefu.adshield.UserListsTest
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" PrivacyUpstreamW5Test "$ROOT_DIR/res/raw/blocklist.txt"
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" DnsSecurityCacheW55Test
java -cp "$BUILD_DIR/test_classes:$BUILD_DIR/classes" com.waydefu.adshield.DnsRaceCompatW55Test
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
"$APKSIGNER" sign \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass env:KEYSTORE_PASS \
    --key-pass env:KEY_PASS \
    --out "$BUILD_DIR/signed.apk" \
    "$BUILD_DIR/aligned.apk"

certs="$("$APKSIGNER" verify --verbose --print-certs "$BUILD_DIR/signed.apk")"
printf '%s\n' "$certs"
cert_sha="$(sed -nE 's/^(Signer #1|V[0-9]+\.[0-9]+ Signer:) certificate SHA-256 digest: ([0-9a-f]{64})$/\2/p' <<< "$certs")"
if [[ ! "$cert_sha" =~ ^[0-9a-f]{64}$ || ( -n "$EXPECTED_CERT_SHA256" && "$cert_sha" != "$EXPECTED_CERT_SHA256" ) ]]; then
    echo "ERROR: APK signing certificate SHA-256 is missing or unexpected." >&2
    exit 1
fi
badging="$("$AAPT2" dump badging "$BUILD_DIR/signed.apk")"
package="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<< "$badging")"
version_code="$(sed -n "s/^package: .*versionCode='\([^']*\)'.*/\1/p" <<< "$badging")"
version_name="$(sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" <<< "$badging")"
if [[ -z "$package" || ! "$version_code" =~ ^[0-9]+$ || -z "$version_name" ]]; then
    echo "ERROR: Missing package or version metadata in the signed APK." >&2
    exit 1
fi
printf 'package=%s\nversionCode=%s\nversionName=%s\ncertSha256=%s\n' \
    "$package" "$version_code" "$version_name" "$cert_sha" | tee "$BUILD_DIR/APK-INFO.txt"
chmod 644 "$BUILD_DIR/signed.apk"
mv -fT -- "$BUILD_DIR/signed.apk" "$APK_OUTPUT"
ls -lh "$APK_OUTPUT"
echo "BUILD_SUCCESS: $APK_OUTPUT"
