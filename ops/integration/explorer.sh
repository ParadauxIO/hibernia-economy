#!/usr/bin/env bash
# Sourced by run.sh after its real-player Explorer fixture has committed.
# Uses the existing Paper database; never invokes Playwright's managed DB reset.
EXPLORER_PORT="${IT_EXPLORER_PORT:-3100}"
BROWSER_TEST_ARGS=()
AUTH_ISSUER=https://identity.example.test/realms/test
AUTH_CLIENT=explorer
if [ "$PROFILE" = explorer-keycloak ]; then
  : "${IT_KEYCLOAK_CREDENTIALS:?Path to private JSON credentials for the two disposable test identities}"
  EXPLORER_PORT=5173
  AUTH_ISSUER=https://auth.paradaux.io/realms/minecraft
  AUTH_CLIENT=treasury-explorer
  BROWSER_TEST_ARGS=(keycloak.spec.ts)
else
  BROWSER_TEST_ARGS=(developer-apps.spec.ts ledger.spec.ts)
fi
EXPLORER_URL="http://127.0.0.1:$EXPLORER_PORT"
if [ "$PROFILE" = explorer-keycloak ]; then EXPLORER_URL="http://localhost:$EXPLORER_PORT"; fi
EXPLORER_SECRET="live-disposable-auth-secret-not-for-production"
if [ ! -d "$ROOT/economy-explorer/node_modules" ]; then
  (cd "$ROOT/economy-explorer" && npm ci --ignore-scripts)
fi
if [ "${IT_SKIP_EXPLORER_BUILD:-0}" != 1 ]; then
  log "Building Explorer"
  (cd "$ROOT/economy-explorer" && NEXT_TELEMETRY_DISABLED=1 npm run build >"$WORK/explorer-build.log" 2>&1)
fi
# Explorer sends its writes to this stack's REST API with a real SERVICE key, made
# the way an operator makes one (economy-explorer/scripts/mint-service-token.mjs).
SERVICE_OWNER="00000000-0000-4000-8000-000000000001"
mint() { JWT_SECRET="$JWT_SECRET" node "$ROOT/economy-explorer/scripts/mint-service-token.mjs" --owner "$SERVICE_OWNER" "$@"; }
SERVICE_KEY_ID="$(mint --create | sql -N "$DB_NAME")"
SERVICE_TOKEN="$(mint --key-id "$SERVICE_KEY_ID" 2>"$WORK/service-key.sql")"
sql "$DB_NAME" <"$WORK/service-key.sql"

log "Starting Explorer against the same ledger on :$EXPLORER_PORT"
(cd "$ROOT/economy-explorer" && exec env \
    DB_HOST="$DB_HOST" DB_PORT="$DB_PORT" DB_NAME="$DB_NAME" DB_USERNAME="$DB_USER" DB_PASSWORD="$DB_PASSWORD" \
    AUTH_SECRET="$EXPLORER_SECRET" AUTH_URL="$EXPLORER_URL" AUTH_TRUST_HOST=true \
    AUTH_KEYCLOAK_ISSUER="$AUTH_ISSUER" AUTH_KEYCLOAK_ID="$AUTH_CLIENT" \
    SITE_URL="$EXPLORER_URL" NEXT_TELEMETRY_DISABLED=1 \
    TREASURY_API_BASE_URL="http://127.0.0.1:$REST_PORT" TREASURY_ADMIN_TOKEN="$SERVICE_TOKEN" \
    node node_modules/next/dist/bin/next start --hostname 127.0.0.1 --port "$EXPLORER_PORT" \
    >"$WORK/explorer.log" 2>&1) &
PIDS+=($!)
wait_for_port "$EXPLORER_PORT" 120 Explorer "${PIDS[-1]}"
log "Running same-stack browser assertions"
(cd "$ROOT/economy-explorer" && \
    DB_HOST="$DB_HOST" DB_PORT="$DB_PORT" DB_NAME="$DB_NAME" DB_USERNAME="$DB_USER" DB_PASSWORD="$DB_PASSWORD" \
    E2E_BASE_URL="$EXPLORER_URL" E2E_AUTH_SECRET="$EXPLORER_SECRET" \
    IT_KEYCLOAK_PROFILE="$([ "$PROFILE" = explorer-keycloak ] && echo true || echo false)" \
    IT_KEYCLOAK_CREDENTIALS="${IT_KEYCLOAK_CREDENTIALS:-}" IT_REPO_ROOT="$ROOT" \
    DEVSERVER_DB_URL="jdbc:mariadb://$DB_HOST:$DB_PORT/$DB_NAME?sslMode=disable" DEVSERVER_DB_USER="$DB_USER" DEVSERVER_DB_PASSWORD="$DB_PASSWORD" \
    DEVSERVER_PORT="$MC_PORT" RCON_PORT="$RCON_PORT" RCON_PASSWORD="$RCON_PASSWORD" \
    IT_EXPLORER_FIXTURE="$WORK/explorer-fixture.json" \
    E2E_REST_URL="http://127.0.0.1:$REST_PORT" IT_PLAYERS_FILE="$WORK/explorer-players.json" \
    ./node_modules/.bin/playwright test --config playwright.live-server.config.ts "${BROWSER_TEST_ARGS[@]}")
