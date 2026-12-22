#!/usr/bin/env bash
# S9: version gate of the release workflow.
#
# Usage: check-version.sh <tag> <versionName> <versionCode>    (inside a checkout with all tags)
#   tag          vX.Y.Z (release) or vX.Y.Z-rc.N (release candidate, N = 1, 2, ...)
#   versionName  must be the tag without the "v"
#   versionCode  must be greater than productVersionCode of every other release/RC tag: Android
#                refuses an update whose versionCode does not grow
# Prints prerelease=true|false (a line for $GITHUB_OUTPUT). Exit 1 with ::error:: otherwise.
set -euo pipefail
tag=${1:?tag}; name=${2:?versionName}; code=${3:?versionCode}
die() { echo "::error::check-version: $*" >&2; exit 1; }
n='(0|[1-9][0-9]*)'
format="v$n\.$n\.$n(-rc\.[1-9][0-9]*)?"
is_version_tag() { [[ "$1" =~ ^$format$ ]]; }

is_version_tag "$tag" || die "tag must be vX.Y.Z or vX.Y.Z-rc.N (got: $tag)"
[ "v$name" = "$tag" ] || die "tag $tag does not match versionName $name"
[[ "$code" =~ ^[1-9][0-9]*$ ]] || die "versionCode is not a positive integer (got: $code)"

tags=$(git tag --list 'v*')
grep -qxF "$tag" <<< "$tags" || die "tag $tag not in this checkout (tags not fetched?)"
while read -r t; do
  is_version_tag "$t" || continue
  old=$(git show "refs/tags/$t:app/build.gradle.kts" | sed -n 's/^val productVersionCode = \([0-9][0-9]*\)$/\1/p')
  [[ "$old" =~ ^[0-9]+$ ]] || die "cannot read productVersionCode of $t"
  if [ "$t" = "$tag" ]; then # also proves that the next release will be able to read this one
    [ "$code" = "$old" ] || die "versionCode $code of the APK differs from productVersionCode $old of $t"
    continue
  fi
  [ "$code" -gt "$old" ] || die "versionCode $code of $tag must be greater than $old of $t"
done <<< "$tags"

case "$tag" in *-rc.*) echo "prerelease=true";; *) echo "prerelease=false";; esac
