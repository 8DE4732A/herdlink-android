#!/usr/bin/env bash
# Runs only after the unsigned release build. Secret material is kept off argv,
# away from Gradle, and out of caches and uploaded artifacts.
set -euo pipefail
set +x
umask 077
[[ $# == 2 ]] || { echo "Usage: sign-android-apk.sh UNSIGNED_APK OUTPUT_APK" >&2; exit 2; }
unsigned="$1"
output="$2"
: "${HERDLINK_ANDROID_KEYSTORE_B64:?Missing signing keystore secret}"
: "${HERDLINK_ANDROID_KEYSTORE_PASSWORD:?Missing signing password secret}"
: "${HERDLINK_ANDROID_CERT_SHA256:?Missing pinned certificate fingerprint}"
[[ "$HERDLINK_ANDROID_CERT_SHA256" =~ ^[a-f0-9]{64}$ ]] || { echo "Invalid certificate pin." >&2; exit 1; }
tools_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
[[ -n "$tools_root" ]] || { echo "Android SDK not available." >&2; exit 1; }
# Pin installed build tools to the app's compile SDK generation.
build_tools="$tools_root/build-tools/35.0.0"
[[ -x "$build_tools/apksigner" && -x "$build_tools/zipalign" ]] || { echo "Install Android build-tools 35.0.0." >&2; exit 1; }
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
printf '%s' "$HERDLINK_ANDROID_KEYSTORE_B64" | openssl base64 -d -A > "$work/signing.p12"
unset HERDLINK_ANDROID_KEYSTORE_B64
chmod 600 "$work/signing.p12"
actual="$(keytool -exportcert -storetype PKCS12 -keystore "$work/signing.p12" -alias herdlink -storepass:env HERDLINK_ANDROID_KEYSTORE_PASSWORD | sha256sum | awk '{print $1}')"
[[ "$actual" == "$HERDLINK_ANDROID_CERT_SHA256" ]] || { echo "Keystore certificate does not match pinned fingerprint." >&2; exit 1; }
"$build_tools/zipalign" -P 16 -f 4 "$unsigned" "$work/aligned.apk"
"$build_tools/apksigner" sign --ks "$work/signing.p12" --ks-type PKCS12 --ks-key-alias herdlink \
  --ks-pass env:HERDLINK_ANDROID_KEYSTORE_PASSWORD --key-pass env:HERDLINK_ANDROID_KEYSTORE_PASSWORD \
  --out "$work/signed.apk" "$work/aligned.apk"
unset HERDLINK_ANDROID_KEYSTORE_PASSWORD
verify="$("$build_tools/apksigner" verify --verbose --print-certs "$work/signed.apk")"
printf '%s\n' "$verify"
signed_pin="$(awk '/^Signer #1 certificate SHA-256 digest: / {print $NF}' <<< "$verify")"
[[ "$signed_pin" == "$HERDLINK_ANDROID_CERT_SHA256" ]] || { echo "Signed APK certificate verification failed." >&2; exit 1; }
"$build_tools/zipalign" -c -P 16 4 "$work/signed.apk"
mkdir -p "$(dirname "$output")"
cp "$work/signed.apk" "$output"
printf '%s\n' "$signed_pin" > "$(dirname "$output")/SIGNING_CERT_SHA256.txt"
