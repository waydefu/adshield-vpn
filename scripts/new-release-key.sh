#!/usr/bin/env bash
# Create the release signing key and store it as GitHub Actions secrets for release.yml.
# Run it yourself: the password is read from the terminal and never printed or put on a command line.
set -euo pipefail

REPO="${REPO:-$(gh repo view --json nameWithOwner --jq .nameWithOwner)}"
KS="${RELEASE_KEYSTORE:-${XDG_CONFIG_HOME:-$HOME/.config}/adshield-vpn/release.keystore}"
ALIAS=adshield-release

if [[ -e "$KS" ]]; then
    echo "ERROR: $KS already exists; refusing to replace a release key." >&2
    exit 1
fi
gh auth status >/dev/null

read -rsp "New release key password (12+ characters): " PW; echo
read -rsp "Repeat password: " PW2; echo
if [[ "$PW" != "$PW2" || ${#PW} -lt 12 ]]; then
    echo "ERROR: passwords differ or are shorter than 12 characters." >&2
    exit 1
fi
unset PW2
export PW

umask 077
mkdir -p -- "$(dirname -- "$KS")"
# PKCS12 uses one password for the store and the key.
keytool -genkeypair -storetype PKCS12 -keystore "$KS" -alias "$ALIAS" \
    -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=AdShield" \
    -storepass:env PW -keypass:env PW
CERT="$(keytool -exportcert -keystore "$KS" -alias "$ALIAS" -storepass:env PW | sha256sum | cut -d' ' -f1)"

# Secrets go in on stdin so they never appear in the process list.
base64 -w0 -- "$KS" | gh secret set RELEASE_KEYSTORE_B64 -R "$REPO"
printf '%s' "$ALIAS" | gh secret set RELEASE_KEY_ALIAS -R "$REPO"
printf '%s' "$PW" | gh secret set RELEASE_KEYSTORE_PASS -R "$REPO"
printf '%s' "$PW" | gh secret set RELEASE_KEY_PASS -R "$REPO"
gh variable set RELEASE_CERT_SHA256 -R "$REPO" --body "$CERT"
unset PW

echo
echo "Release key: $KS"
echo "Certificate SHA-256: $CERT"
echo "Back up this file and its password somewhere outside this device (e.g. a password manager)."
echo "Losing either means existing installs can no longer be updated."
