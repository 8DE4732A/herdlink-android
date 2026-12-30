#!/usr/bin/env bash
set -euo pipefail
umask 077
unsigned="$1"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
export HERDLINK_ANDROID_KEYSTORE_PASSWORD="$(openssl rand -hex 32)"
keytool -genkeypair -storetype PKCS12 -keystore "$work/test.p12" -alias herdlink \
  -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Ephemeral CI Fixture" \
  -storepass:env HERDLINK_ANDROID_KEYSTORE_PASSWORD -keypass:env HERDLINK_ANDROID_KEYSTORE_PASSWORD >/dev/null
export HERDLINK_ANDROID_KEYSTORE_B64="$(base64 < "$work/test.p12" | tr -d '\r\n')"
export HERDLINK_ANDROID_CERT_SHA256="$(keytool -exportcert -storetype PKCS12 -keystore "$work/test.p12" -alias herdlink -storepass:env HERDLINK_ANDROID_KEYSTORE_PASSWORD | sha256sum | awk '{print $1}')"
bash scripts/sign-android-apk.sh "$unsigned" "$work/one/first.apk"
bash scripts/sign-android-apk.sh "$unsigned" "$work/two/second.apk"
cmp "$work/one/SIGNING_CERT_SHA256.txt" "$work/two/SIGNING_CERT_SHA256.txt"
if HERDLINK_ANDROID_CERT_SHA256="$(printf '0%.0s' {1..64})" bash scripts/sign-android-apk.sh "$unsigned" "$work/wrong/invalid.apk"; then
  echo "Expected mismatched certificate to be rejected" >&2; exit 1
fi
[[ ! -e "$work/wrong/invalid.apk" ]]
echo "Signing twice produced the same verified certificate; mismatch was rejected."
