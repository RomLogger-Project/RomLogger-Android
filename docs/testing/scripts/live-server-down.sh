#!/usr/bin/env bash
# Remove exactly what live-server-up.sh recorded in <state-dir>: the uvicorn process, the rl_live_*
# PostgreSQL database and role, the detached worktree and the state dir itself. Nothing else.
#
#   bash docs/testing/scripts/live-server-down.sh <state-dir>
set -uo pipefail

STATE=${1:?usage: live-server-down.sh <state-dir printed by live-server-up.sh>}
[ -f "$STATE/.romlogger-live-state" ] && [ -f "$STATE/state" ] || { echo "not a live-server state dir: $STATE" >&2; exit 2; }
get() { sed -n "s/^$1=//p" "$STATE/state" | tail -1; }
REPO=$(get repo); PSQL_ADMIN=$(get psql_admin)
PID=$(get server_pid); ROLE=$(get pg_role); DB=$(get pg_db); WT=$(get worktree)
psql_admin() { $PSQL_ADMIN -v ON_ERROR_STOP=1 -X -q "$@"; }
rc=0

if [ -n "$PID" ] && grep -qa uvicorn "/proc/$PID/cmdline" 2>/dev/null; then
  kill "$PID"; for _ in $(seq 1 20); do kill -0 "$PID" 2>/dev/null || break; sleep 0.25; done
  kill -0 "$PID" 2>/dev/null && kill -9 "$PID"
fi
if [ -n "$DB" ]; then
  case "$DB" in rl_live_*) psql_admin -c "DROP DATABASE IF EXISTS $DB WITH (FORCE)" || rc=1 ;; *) echo "refusing to drop $DB" >&2; rc=1 ;; esac
fi
if [ -n "$ROLE" ]; then
  case "$ROLE" in rl_live_*) psql_admin -c "DROP ROLE IF EXISTS $ROLE" || rc=1 ;; *) echo "refusing to drop $ROLE" >&2; rc=1 ;; esac
fi
if [ -n "$WT" ]; then
  git -C "$REPO" worktree remove --force "$WT" || rc=1
  git -C "$REPO" worktree prune
fi
if [ "$rc" = 0 ]; then rm -rf -- "$STATE"; echo "removed $STATE"; else echo "partial cleanup; state kept in $STATE" >&2; fi
exit $rc
