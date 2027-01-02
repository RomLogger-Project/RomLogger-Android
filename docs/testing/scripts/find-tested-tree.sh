#!/usr/bin/env bash
# Prints "true" when exactly the files of HEAD already passed this workflow in a pull request, else "false".
# The last job of a complete pull request run uploads an artifact named after the tree it tested. Artifacts of
# forks do not count, and any doubt or API error means "false": then everything runs. Needs actions: read.
set -uo pipefail
repo="repos/$GITHUB_REPOSITORY"
name="tested-tree-$(git rev-parse 'HEAD^{tree}')"
runs=$(gh api "$repo/actions/artifacts?name=$name&per_page=20" --jq '.artifacts[]
  | select(.expired | not) | .workflow_run | select(.head_repository_id == .repository_id) | .id') || runs=
for run in $runs; do
  ok=$(gh api "$repo/actions/runs/$run" --jq '.event == "pull_request" and .status == "completed"
    and .conclusion == "success" and .path == ".github/workflows/android.yml"') || ok=false
  if [ "$ok" = true ]; then echo "$name: passed in $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$run" >&2; echo true; exit 0; fi
done
echo "$name: not tested yet" >&2
echo false
