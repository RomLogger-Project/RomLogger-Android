#!/usr/bin/env bash
# Waits for the job `build` of this workflow run, so that an emulator can be installed and booted while the
# APKs are still being built. Exit 1 when that job does not succeed. Needs GH_TOKEN with actions: read.
set -uo pipefail
api="repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/jobs?filter=latest&per_page=100"
end=$((SECONDS + ${WAIT_TIMEOUT_S:-1200}))
while [ $SECONDS -lt $end ]; do
  result=$(gh api "$api" --jq '.jobs[] | select(.name == "build") | .conclusion // "running"' 2>/dev/null) || result="no answer"
  case "$result" in
    success) echo "build: success (waited ${SECONDS}s)"; exit 0;;
    failure|cancelled|skipped|timed_out) echo "::error::no APK to test: the job build ended with $result"; exit 1;;
  esac
  sleep 8
done
echo "::error::the job build did not finish in time (last answer: ${result:-none})"; exit 1
