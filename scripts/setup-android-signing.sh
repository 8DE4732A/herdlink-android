#!/usr/bin/env bash
# Run on the owner's computer. No private signing material enters the checkout.
set -euo pipefail
set +x
umask 077
repo="8DE4732A/herdlink-android"
dir="${1:-$HOME/.config/herdlink/android-signing}"
key="$dir/herdlink.p12"
pass="$dir/herdlink.password"
pin_name=HERDLINK_ANDROID_CERT_SHA256
key_name=HERDLINK_ANDROID_KEYSTORE_B64
pass_name=HERDLINK_ANDROID_KEYSTORE_PASSWORD
die() { printf '%s\n' "$*" >&2; exit 1; }
for cmd in gh keytool openssl shasum base64; do
  command -v "$cmd" >/dev/null || die "Missing $cmd; install GitHub CLI and a JDK first."
done
gh auth status --hostname github.com >/dev/null 2>&1 || die "Run gh auth login first."
# Inspect names and the public pin only. Never fetch or print secret values.
existing_pin="$(gh variable list -R "$repo" --json name,value --jq '.[] | select(.name == "HERDLINK_ANDROID_CERT_SHA256") | .value')"
existing_names="$(gh secret list -R "$repo" --json name --jq '.[].name')"
if [[ -z "$existing_pin" ]] && { grep -Fxq "$key_name" <<< "$existing_names" || grep -Fxq "$pass_name" <<< "$existing_names"; }; then
  die "Signing secrets already exist without a certificate pin. Refusing to overwrite them."
fi
[[ ! -L "$dir" && ! -L "$key" && ! -L "$pass" ]] || die "Refusing symlink signing paths."
if [[ ! -f "$key" || ! -f "$pass" ]]; then
  [[ -z "$existing_pin" ]] || die "A certificate is already pinned. Restore the original local keystore and password; do not generate a replacement."
  [[ ! -e "$key" && ! -e "$pass" ]] || die "Incomplete local signing backup. Restore both files or move the incomplete files aside."
  mkdir -p "$dir"
  chmod 700 "$dir"
  openssl rand -hex 32 > "$pass"
  keytool -genkeypair -storetype PKCS12 -keystore "$key" -alias herdlink \
    -keyalg RSA -keysize 3072 -sigalg SHA256withRSA -validity 10000 \
    -dname "CN=HerdLink Android, O=HerdLink" -storepass:file "$pass" -keypass:file "$pass" >/dev/null
fi
chmod 600 "$key" "$pass"
pin="$(keytool -exportcert -storetype PKCS12 -keystore "$key" -alias herdlink -storepass:file "$pass" | shasum -a 256 | awk '{print $1}')"
[[ "$pin" =~ ^[a-f0-9]{64}$ ]] || die "Could not obtain a valid certificate fingerprint."
[[ -z "$existing_pin" || "$existing_pin" == "$pin" ]] || die "Local certificate differs from the pinned signing certificate. Refusing key rotation."
# A pinned incomplete upload may safely be retried with the same local files.
# Set the public pin first so any interruption cannot authorize a different key.
if [[ -z "$existing_pin" ]]; then
  gh variable set "$pin_name" -R "$repo" --body "$pin"
fi
if grep -Fxq "$key_name" <<< "$existing_names" && grep -Fxq "$pass_name" <<< "$existing_names"; then
  printf 'Signing secrets already configured for certificate %s. No values changed.\n' "$pin"
else
  base64 < "$key" | tr -d '\r\n' | gh secret set "$key_name" -R "$repo"
  tr -d '\r\n' < "$pass" | gh secret set "$pass_name" -R "$repo"
  printf 'Signing secrets configured for certificate %s.\n' "$pin"
fi
printf 'Keep an encrypted backup of these two files (not in Git):\n%s\n%s\n' "$key" "$pass"
