#!/usr/bin/env bash
set -euo pipefail
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/bin" "$work/state"
export MOCK_GH_STATE="$work/state"
# Fake GitHub writes: store only secret names, never actual values.
cat > "$work/bin/gh" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
case "$1:$2" in
  auth:status) exit 0 ;;
  variable:list) if [[ -f "$MOCK_GH_STATE/pin" ]]; then cat "$MOCK_GH_STATE/pin"; fi ;;
  variable:set) printf '%s' "${*: -1}" > "$MOCK_GH_STATE/pin" ;;
  secret:list) if [[ -f "$MOCK_GH_STATE/names" ]]; then cat "$MOCK_GH_STATE/names"; fi ;;
  secret:set)
    [[ "$(wc -c | tr -d ' ')" -gt 0 ]]
    printf '%s\n' "$3" >> "$MOCK_GH_STATE/names"
    ;;
  *) exit 1 ;;
esac
MOCK
chmod +x "$work/bin/gh"
export PATH="$work/bin:$PATH"
bash scripts/setup-android-signing.sh "$work/owner"
[[ -s "$work/owner/herdlink.p12" && -s "$work/owner/herdlink.password" ]]
original="$(cat "$work/state/pin")"
[[ "$original" =~ ^[0-9a-f]{64}$ ]]
[[ "$(wc -l < "$work/state/names" | tr -d ' ')" == 2 ]]
bash scripts/setup-android-signing.sh "$work/owner"
[[ "$(cat "$work/state/pin")" == "$original" ]]
[[ "$(wc -l < "$work/state/names" | tr -d ' ')" == 2 ]]
if bash scripts/setup-android-signing.sh "$work/missing"; then exit 1; fi
[[ ! -e "$work/missing/herdlink.p12" ]]
printf '%064d' 0 > "$work/state/pin"
if bash scripts/setup-android-signing.sh "$work/owner"; then exit 1; fi
[[ "$(wc -l < "$work/state/names" | tr -d ' ')" == 2 ]]
echo "Signing setup is idempotent and refuses missing or mismatched signing backups."
