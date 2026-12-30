#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
cd "$work"
git init -q
git config user.name ReleaseFixture
git config user.email fixture@example.invalid
mkdir -p app .github
printf 'versionName = "0.1.0"\n' > app/build.gradle.kts
printf '%s\n' v0.1.0 > .github/first-release-v0.1.0
git add .
git commit -qm main
sha="$(git rev-parse HEAD)"
git update-ref refs/remotes/origin/main "$sha"
[[ "$(bash "$root/scripts/release-ref.sh" refs/tags/v0.1.0 "$sha")" == v0.1.0 ]]
[[ "$(bash "$root/scripts/release-ref.sh" refs/heads/main "$sha")" == v0.1.0 ]]
if bash "$root/scripts/release-ref.sh" refs/tags/v0.2.0 "$sha"; then exit 1; fi
if bash "$root/scripts/release-ref.sh" refs/tags/v00.1.0 "$sha"; then exit 1; fi
if bash "$root/scripts/release-ref.sh" refs/heads/feature/mvp "$sha"; then exit 1; fi
git commit --allow-empty -qm off-main
if bash "$root/scripts/release-ref.sh" refs/tags/v0.1.0 "$(git rev-parse HEAD)"; then exit 1; fi
echo "Release ref and version guard passed."
