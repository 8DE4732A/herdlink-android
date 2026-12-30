#!/usr/bin/env bash
# Validate that a release corresponds to the requested version and to main.
set -euo pipefail
ref="${1:?git ref required}"
commit="${2:?commit required}"
case "$ref" in
  refs/tags/v*) tag="${ref#refs/tags/}" ;;
  refs/heads/main)
    # Explicit, one-time bootstrap added with the first release PR.
    [[ -f .github/first-release-v0.1.0 ]] || { echo "No initial release marker" >&2; exit 1; }
    tag="$(tr -d '\r\n' < .github/first-release-v0.1.0)"
    [[ "$tag" == v0.1.0 ]] || exit 1
    ;;
  *) echo "Release requires a version tag or the initial main merge." >&2; exit 1 ;;
esac
[[ "$tag" =~ ^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || { echo "Expected a stable vMAJOR.MINOR.PATCH tag" >&2; exit 1; }
[[ "$commit" =~ ^[0-9a-f]{40}$ ]] || { echo "Invalid commit" >&2; exit 1; }
[[ "$(git rev-parse HEAD)" == "$commit" ]] || { echo "Checkout does not match release commit" >&2; exit 1; }
git merge-base --is-ancestor "$commit" refs/remotes/origin/main || { echo "Release target is not on main" >&2; exit 1; }
version="$(sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)"
[[ "$tag" == "v$version" ]] || { echo "Tag must match Android versionName." >&2; exit 1; }
printf '%s\n' "$tag"
