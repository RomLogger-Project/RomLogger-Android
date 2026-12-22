#!/usr/bin/env bash
# Start a disposable RomRaiderServer (product_v1) on 127.0.0.1 for LiveServerSensorContractTest.
#
#   LIVE_SERVER_REPO=/path/to/RomRaiderServer bash docs/testing/scripts/live-server-up.sh [SERVER_SHA]
#
# Creates ONLY: a temp state dir, a detached git worktree of SERVER_SHA inside it, a venv inside it,
# a PostgreSQL role+database named rl_live_<random>, one synthetic vehicle/device with a random token
# generated now, and a uvicorn process bound to 127.0.0.1. Everything is recorded in the state dir;
# live-server-down.sh <state-dir> removes exactly that. Synthetic data only; never production.
#
# Env:
#   LIVE_SERVER_REPO   (required) local clone of RomRaiderServer (fetched by you beforehand)
#   LIVE_SERVER_PORT   default 18080 (loopback only)
#   LIVE_PG_PORT       default 5432 (PostgreSQL on 127.0.0.1, must already be running)
#   LIVE_VENV          optional existing venv with the Server requirements (reused, never deleted)
#   LIVE_SIMULATED_PLAN_DELIVERY=1  start uvicorn with ROMLOGGER_ENABLE_COMMAND_CLAIM=true and
#                      ROMLOGGER_ENABLE_SIMULATED_PLAN_DELIVERY=true (isolated S4-A3 plan E2E only;
#                      the Server still delivers plans only to devices marked simulated by the CLI)
#   LIVE_TLS_CERT / LIVE_TLS_KEY / LIVE_TLS_CA  optional PEM files: serve HTTPS (the app's pairing is
#                      https-only); the certificate must also cover 127.0.0.1
#   LIVE_PSQL_ADMIN    command that runs psql as a role allowed to CREATE ROLE/DATABASE.
#                      (local socket, peer auth). default: "runuser -u postgres -- psql -p $LIVE_PG_PORT -d postgres"
#                      as root, else "sudo -u postgres psql -p $LIVE_PG_PORT -d postgres"
set -euo pipefail

REPO=${LIVE_SERVER_REPO:?set LIVE_SERVER_REPO to a local RomRaiderServer clone}
SHA_ARG=${1:-origin/main}
PORT=${LIVE_SERVER_PORT:-18080}
PG_PORT=${LIVE_PG_PORT:-5432}
if [ -n "${LIVE_PSQL_ADMIN:-}" ]; then PSQL_ADMIN=$LIVE_PSQL_ADMIN
elif [ "$(id -u)" = 0 ]; then PSQL_ADMIN="runuser -u postgres -- psql -p $PG_PORT -d postgres"
else PSQL_ADMIN="sudo -u postgres psql -p $PG_PORT -d postgres"; fi
psql_admin() { $PSQL_ADMIN -v ON_ERROR_STOP=1 -X -q "$@"; }

SHA=$(git -C "$REPO" rev-parse --verify "${SHA_ARG}^{commit}")
pg_isready -q -h 127.0.0.1 -p "$PG_PORT" || { echo "PostgreSQL is not accepting connections on 127.0.0.1:$PG_PORT" >&2; exit 2; }
if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; then echo "127.0.0.1:$PORT is already in use" >&2; exit 2; fi

STATE=$(mktemp -d "${TMPDIR:-/tmp}/romlogger-live.XXXXXX")
touch "$STATE/.romlogger-live-state"
echo "repo=$REPO" > "$STATE/state"
echo "server_sha=$SHA" >> "$STATE/state"
echo "pg_port=$PG_PORT" >> "$STATE/state"
echo "psql_admin=$PSQL_ADMIN" >> "$STATE/state"
on_error() { echo "live-server-up failed; cleaning up what was created" >&2; bash "$(dirname "$0")/live-server-down.sh" "$STATE" || true; }
trap on_error ERR

git -C "$REPO" worktree add -q --detach "$STATE/server" "$SHA"
echo "worktree=$STATE/server" >> "$STATE/state"

if [ -n "${LIVE_VENV:-}" ]; then
  VENV=$LIVE_VENV
  "$VENV/bin/python" -c "import fastapi, psycopg, uvicorn" || { echo "LIVE_VENV lacks the Server requirements" >&2; exit 2; }
else
  VENV="$STATE/venv"
  python3 -m venv "$VENV"
  "$VENV/bin/pip" install -q --disable-pip-version-check -r "$STATE/server/requirements.txt"
fi

NAME="rl_live_$(head -c 6 /dev/urandom | od -An -tx1 | tr -d ' \n')"
PW=$(head -c 18 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')
psql_admin -c "CREATE ROLE $NAME LOGIN PASSWORD '$PW'"
echo "pg_role=$NAME" >> "$STATE/state"
psql_admin -c "CREATE DATABASE $NAME OWNER $NAME"
echo "pg_db=$NAME" >> "$STATE/state"

export DATABASE_URL="postgresql://$NAME:$PW@127.0.0.1:$PG_PORT/$NAME"
(cd "$STATE/server" && "$VENV/bin/python" -m product_v1.migrate upgrade) > "$STATE/migrate.log" 2>&1
# The Server's own provisioning CLI: random token, only its SHA-256 is stored in the DB.
(cd "$STATE/server" && "$VENV/bin/python" -m product_v1.admin --display-name "Synthetic live-test vehicle") > "$STATE/device.json"
chmod 600 "$STATE/device.json"

SERVER_ENV=(ROMLOGGER_ENROLLMENT_SECRET="$(head -c 32 /dev/urandom | base64)") # pairing codes of this DB only
if [ "${LIVE_SIMULATED_PLAN_DELIVERY:-}" = 1 ]; then
  SERVER_ENV+=(ROMLOGGER_ENABLE_COMMAND_CLAIM=true ROMLOGGER_ENABLE_SIMULATED_PLAN_DELIVERY=true)
  echo "simulated_plan_delivery=1" >> "$STATE/state"
fi
SCHEME=http; TLS_ARGS=()
if [ -n "${LIVE_TLS_CERT:-}" ]; then
  SCHEME=https; TLS_ARGS=(--ssl-certfile "$LIVE_TLS_CERT" --ssl-keyfile "${LIVE_TLS_KEY:?}")
  export SSL_CERT_FILE=${LIVE_TLS_CA:?} # for the health checks below
fi
(cd "$STATE/server" && exec env "${SERVER_ENV[@]}" nohup "$VENV/bin/uvicorn" product_v1.api:app --host 127.0.0.1 --port "$PORT" \
  ${TLS_ARGS[@]+"${TLS_ARGS[@]}"}) \
  > "$STATE/server.log" 2>&1 &
echo "server_pid=$!" >> "$STATE/state"
for _ in $(seq 1 60); do
  if python3 -c "import urllib.request,sys; urllib.request.urlopen('$SCHEME://127.0.0.1:$PORT/health', timeout=1)" 2>/dev/null; then break; fi
  sleep 0.5
done
python3 -c "import urllib.request; urllib.request.urlopen('$SCHEME://127.0.0.1:$PORT/health', timeout=2)"

umask 077
# Admin helper for the env-gated S4-A3 tests: runs `python -m <module> ...` (Server CLIs:
# product_v1.admin, product_v1.credentials, product_v1.measurement.cli) against THIS disposable DB.
cat > "$STATE/admin.sh" <<ADMIN
#!/usr/bin/env bash
set -euo pipefail
cd "$STATE/server"
export DATABASE_URL="$DATABASE_URL"
export ${SERVER_ENV[*]@Q}
exec "$VENV/bin/python" -m "\$@"
ADMIN
chmod 700 "$STATE/admin.sh"
# S11: list / request / status exactly as the AI's MCP tools do it (live-measurement.py), same Server code and switches.
TOOL=$(cd "$(dirname "$0")" && pwd)/live-measurement.py
{ grep -v '^exec ' "$STATE/admin.sh"; printf 'exec env PYTHONPATH=. %q %q "$@"\n' "$VENV/bin/python" "$TOOL"; } > "$STATE/measure.sh"
chmod 700 "$STATE/measure.sh"
# Test-only SQL helper for synthetic rows the Server has no CLI for (e.g. a queued
# suspend_ai_changes on an approved scope, as the Server's own M3 tests do). THIS disposable DB only.
cat > "$STATE/sql.sh" <<SQL
#!/usr/bin/env bash
set -euo pipefail
exec psql "$DATABASE_URL" -v ON_ERROR_STOP=1 -At -c "\$1"
SQL
chmod 700 "$STATE/sql.sh"
# Runs python in the Server's tree with the Server's own switches: for service functions without a CLI
# (S12 display requests, normally called by the admin API / MCP). THIS disposable DB only.
cat > "$STATE/py.sh" <<PYSH
#!/usr/bin/env bash
set -euo pipefail
cd "$STATE/server"
export DATABASE_URL="$DATABASE_URL"
exec env ${SERVER_ENV[@]+"${SERVER_ENV[@]}"} "$VENV/bin/python" "\$@"
PYSH
chmod 700 "$STATE/py.sh"
python3 - "$STATE/device.json" "$SCHEME://127.0.0.1:$PORT" "$STATE/admin.sh" > "$STATE/env.sh" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
print(f"export ROMLOGGER_LIVE_SERVER_URL={sys.argv[2]}")
print(f"export ROMLOGGER_LIVE_SERVER_TOKEN={d['device_token']}")
print(f"export ROMLOGGER_LIVE_SERVER_DEVICE_ID={d['device_id']}")
print(f"export ROMLOGGER_LIVE_SERVER_VEHICLE_ID={d['vehicle_id']}")
print(f"export ROMLOGGER_LIVE_ADMIN_CMD='bash {sys.argv[3]}'")
print(f"export ROMLOGGER_LIVE_SQL_CMD='bash {sys.argv[3][:-len('admin.sh')]}sql.sh'")
print(f"export ROMLOGGER_LIVE_MEASURE_CMD='bash {sys.argv[3][:-len('admin.sh')]}measure.sh'")
print(f"export ROMLOGGER_LIVE_PY_CMD='bash {sys.argv[3][:-len('admin.sh')]}py.sh'")
PY
trap - ERR

cat <<EOF
Disposable Server is up (synthetic data only).
  server sha : $SHA
  url        : $SCHEME://127.0.0.1:$PORT
  state dir  : $STATE   (logs: server.log, migrate.log)
Next:
  source $STATE/env.sh      # exports ROMLOGGER_LIVE_SERVER_* (token is test-only; do not paste it anywhere)
  ./gradlew :core:test --tests '*LiveServer*'
  bash docs/testing/scripts/live-server-down.sh $STATE
EOF
