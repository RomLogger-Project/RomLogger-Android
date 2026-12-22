#!/usr/bin/env bash
# S9: tests of scripts/release/check-version.sh and draft-release.sh with a throwaway git
# repository and a fake `gh`. No network, no key, no real tag or release.
set -u
root=$(cd "$(dirname "$0")/../../.." && pwd)
CHECK=$root/scripts/release/check-version.sh
DRAFT=$root/scripts/release/draft-release.sh
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
fails=0
# expect <ok|fail> <text the output must contain> <command...>
expect() {
  local want=$1 text=$2 out rc; shift 2
  out=$("$@" 2>&1); rc=$?
  [ $rc -eq 0 ] && rc=ok || rc=fail
  if [ $rc = "$want" ] && grep -qF -- "$text" <<< "$out"; then
    echo "PASS $want: ${*##*/}"
  else echo "FAIL (want $want '$text', got $rc): ${*##*/}: $out"; fails=$((fails + 1)); fi
}

mkdir -p "$W/github/o/r"
cd "$W/github/o/r" || exit 1
git init -q .
git config user.name test; git config user.email test@example.invalid
git config commit.gpgsign false; git config tag.gpgsign false
mkdir -p app docs/release/notes "$W/out" "$W/bin"
echo apk > "$W/out/RomLogger.apk"
version() { # version <name> <code>: commit and tag it like the owner does
  printf 'val productVersion = "%s"\nval productVersionCode = %s\n' "$1" "$2" > app/build.gradle.kts
  echo notes > "docs/release/notes/v$1.md"
  git add -A; git commit -qm "$1"; git tag "v$1"
}

# --- version gate: rc.1 -> rc.2 -> rc.10 -> release -----------------------------------
version 0.1.0-rc.1 100
expect ok prerelease=true "$CHECK" v0.1.0-rc.1 0.1.0-rc.1 100
expect fail "does not match versionName" "$CHECK" v0.1.0-rc.1 0.1.0 100
expect fail "not in this checkout" "$CHECK" v0.1.0-rc.2 0.1.0-rc.2 101
version 0.1.0-rc.2 100
expect fail "must be greater than 100 of v0.1.0-rc.1" "$CHECK" v0.1.0-rc.2 0.1.0-rc.2 100
version 0.1.0-rc.10 101
git tag -d v0.1.0-rc.2 > /dev/null
expect ok prerelease=true "$CHECK" v0.1.0-rc.10 0.1.0-rc.10 101
version 0.1.0 101
expect fail "must be greater than 101 of v0.1.0-rc.10" "$CHECK" v0.1.0 0.1.0 101
expect fail "differs from productVersionCode 101" "$CHECK" v0.1.0 0.1.0 102
git tag -d v0.1.0 > /dev/null; version 0.1.0 "102 // comment"
expect fail "cannot read productVersionCode of v0.1.0" "$CHECK" v0.1.0 0.1.0 102
git tag -d v0.1.0 > /dev/null; version 0.1.0 102
expect ok prerelease=false "$CHECK" v0.1.0 0.1.0 102
git tag -a v0.0.9 -m old HEAD # annotated tags count too
expect fail "must be greater than 102 of v0.0.9" "$CHECK" v0.1.0 0.1.0 102
for bad in v0.1 0.1.0 v0.1.0-rc v0.1.0-rc.0 v0.1.0-rc.01 v0.1.0-rc.1.2 v0.1.0-RC.1 v0.1.0-beta.1 v0.1.0-updatetest1 v01.1.0 $'v0.1.0\nv0.1.1'; do
  expect fail "tag must be" "$CHECK" "$bad" "${bad#v}" 200
done
expect fail "not a positive integer" "$CHECK" v0.1.0 0.1.0 x

# The format check that release.yml runs before the checkout must accept the same tags.
re=$(sed -n "s/.*grep -Eqx '\(v[^']*\)'.*/\1/p" "$root/.github/workflows/release.yml")
expect ok v0.1.0-rc.1 grep -Ex "$re" <<< v0.1.0-rc.1
expect ok v0.1.0 grep -Ex "$re" <<< v0.1.0
for bad in v0.1.0-rc.0 v0.1.0-beta.1 v0.1.0-rc.1x; do expect fail "" grep -Ex "$re" <<< "$bad"; done

# --- draft: the fake gh lists $EXISTING as releases and prints the create arguments -------
cat > "$W/bin/gh" <<'GH'
#!/usr/bin/env bash
if [ "$1" = api ]; then echo "$EXISTING"; else echo "CREATE $*"; fi
GH
chmod +x "$W/bin/gh"
export PATH="$W/bin:$PATH" EXISTING=v0.0.1 GITHUB_REPOSITORY=o/r GITHUB_SERVER_URL="file://$W/github"
rc=$(git rev-parse 'v0.1.0-rc.10^{commit}'); rel=$(git rev-parse 'v0.1.0^{commit}')
expect ok "CREATE release create v0.1.0-rc.10 --draft --prerelease --verify-tag" "$DRAFT" v0.1.0-rc.10 "$rc" true "$W/out"
expect ok "CREATE release create v0.1.0 --draft --verify-tag" "$DRAFT" v0.1.0 "$rel" false "$W/out"
expect fail "must be a pre-release" "$DRAFT" v0.1.0-rc.10 "$rc" false "$W/out"
expect fail "must not be a pre-release" "$DRAFT" v0.1.0 "$rel" true "$W/out"
expect fail "now points to" "$DRAFT" v0.1.0 "$rc" false "$W/out"
EXISTING=v0.1.0-rc.10 expect fail "already exists" "$DRAFT" v0.1.0-rc.10 "$rc" true "$W/out"

echo "check-release-scripts: FAIL count $fails"
[ $fails -eq 0 ]
