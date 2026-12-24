#!/usr/bin/env bash
# S7-C/S9: create the DRAFT GitHub Release of a signed APK. Never publishes, never replaces.
#
# Usage: draft-release.sh <tag> <built commit> <prerelease: true|false> <asset dir>
#   GH_TOKEN, GH_REPO, GITHUB_REPOSITORY, GITHUB_SERVER_URL as set by the release workflow.
# prerelease=true (RC) marks the draft as pre-release, so GitHub never shows it as "Latest".
set -euo pipefail
tag=${1:?tag}; sha=${2:?commit}; prerelease=${3:?prerelease}; dir=${4:?asset dir}
die() { echo "::error::draft-release: $*" >&2; exit 1; }
# Both values come from the same tag; a mismatch would publish an RC as the latest release.
case "$tag:$prerelease" in
  *-rc.*:true) flags=(--prerelease);;
  *-rc.*:*) die "$tag must be a pre-release (got: $prerelease)";;
  *:false) flags=();;
  *) die "$tag must not be a pre-release (got: $prerelease)";;
esac
# The approval can come much later: the tag must still be the commit that was built.
tagged=$(git ls-remote "$GITHUB_SERVER_URL/$GITHUB_REPOSITORY" "refs/tags/$tag" "refs/tags/$tag^{}" | tail -1 | cut -f1)
[ "$tagged" = "$sha" ] || die "$tag now points to $tagged, built $sha"
# Never replace an existing release or draft: delete a wrong draft by hand first.
existing=$(gh api "repos/$GITHUB_REPOSITORY/releases?per_page=100" --jq '.[].tag_name')
if grep -qxF "$tag" <<< "$existing"; then die "a release or draft for $tag already exists"; fi
gh release create "$tag" --draft "${flags[@]}" --verify-tag --title "RomLogger $tag" \
  --notes-file "docs/release/notes/$tag.md" "$dir"/*
