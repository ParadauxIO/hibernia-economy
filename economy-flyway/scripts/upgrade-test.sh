#!/usr/bin/env bash
# =============================================================================
# upgrade-test.sh — prove this checkout's migrations apply on top of a database
# that was migrated by an earlier revision and already holds awkward data, the
# way production is upgraded.
#
#   economy-flyway/scripts/upgrade-test.sh <base-ref>
#
#   1. validate the migration guard, drop + recreate $DB_NAME and migrate it
#      with <base-ref>'s migrations (extracted with `git archive`, passed via
#      -PflywayLocations); the pinned pre-cutover release base stops at V15,
#      matching the deployed schema documented in wiki/release-runbook.md;
#   2. migrate it again with this checkout's migrations;
#   3. flywayValidate — applied history vs the files on disk;
#   4. run ops/money-invariants.sql and require status OK, so a migration that
#      breaks the ledger invariants (or the queries behind them) fails here.
#      $DB_NAME is left in place holding only the rows migrations insert: the
#      CI steps after this one read the schema from it, and one of them
#      refuses a database with players in it;
#   5. upgrade a second database the same way (${DB_NAME}_dirty, also DROPPED),
#      loading <base-ref>'s dirty-data seed (fixtures/dirty-data/seed.sql)
#      between the two migrations: name clashes, blank and padded names, and
#      money in the ledger. A migration that only installs on clean data fails
#      here. A base without the file skips this step;
#   6. in a third database (${DB_NAME}_seed, also DROPPED): migrate with this
#      checkout's migrations, load this checkout's seed and require the money
#      invariants again, so the seed the next change is tested against is known
#      to load;
#   7. replay the withdrawn V40 (fixtures/withdrawn-namespace) as the next
#      migration on that seeded database and require its preflight to refuse
#      it. That is the migration this seed exists to catch; if it ever applies,
#      the seed has lost the rows that matter.
#
# Runs check-migrations.mjs first: it rejects edits to already-merged scripts,
# which this test would otherwise report as a checksum mismatch in step 2.
#
# Connection: DB_HOST (loopback only), DB_PORT (3306), DB_USER (root), DB_PASSWORD,
# DB_NAME (economy_upgrade; must look disposable, see ops/integration/disposable-db.sh). Needs Node 22, JDK 25 and a mariadb/mysql client on
# PATH. CI runs this in the `migrations` job of .github/workflows/ci.yml.
# =============================================================================
set -euo pipefail

BASE_REF="${1:?usage: upgrade-test.sh <base-ref>}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MIGRATIONS="economy-flyway/src/main/resources/db/migration"
FIXTURES="economy-flyway/scripts/fixtures"
SEED="$FIXTURES/dirty-data/seed.sql"

DB_HOST="${DB_HOST:-127.0.0.1}"
DB_PORT="${DB_PORT:-3306}"
DB_USER="${DB_USER:-root}"
DB_PASSWORD="${DB_PASSWORD:?set DB_PASSWORD}"
DB_NAME="${DB_NAME:-economy_upgrade}"
DIRTY_DB="${DB_NAME}_dirty"
SEED_DB="${DB_NAME}_seed"

# This script drops all three databases: refuse anything that is not a scratch
# database on this machine (the Explorer reads the same DB_* names, so a shell
# prepared for it must not reach this far).
# shellcheck source=ops/integration/disposable-db.sh
. "$ROOT/ops/integration/disposable-db.sh"
for db in "$DB_NAME" "$DIRTY_DB" "$SEED_DB"; do
  require_disposable_db "$DB_HOST" "$db" "drop and recreate" || exit 2
done

# Check before touching the database. The guard owns the exact historical
# exception and fails closed if any migration differs from the permitted blobs.
BASE_TARGET="$(node "$ROOT/economy-flyway/scripts/check-migrations.mjs" "$BASE_REF" --upgrade-target)"
BASE_EXCLUDES="$(node "$ROOT/economy-flyway/scripts/check-migrations.mjs" "$BASE_REF" --upgrade-excludes)"
BASE_TARGET_ARGS=()
if [ -n "$BASE_TARGET" ]; then
  echo "==> Pre-cutover release baseline: migrate base through V$BASE_TARGET"
  BASE_TARGET_ARGS=("-Dflyway.target=$BASE_TARGET")
fi

SQL_CLIENT="$(command -v mariadb || command -v mysql)"
sql() { MYSQL_PWD="$DB_PASSWORD" "$SQL_CLIENT" --protocol=tcp -h "$DB_HOST" -P "$DB_PORT" -u "$DB_USER" "$@"; }

export FLYWAY_USER="$DB_USER" FLYWAY_PASSWORD="$DB_PASSWORD"
# flyway_on <database> <task> [gradle args…]
flyway_on() {
  (cd "$ROOT" && FLYWAY_URL="jdbc:mysql://$DB_HOST:$DB_PORT/$1" FLYWAY_SCHEMA="$1" \
     sh ./gradlew --console=plain ":economy-flyway:$2" "${@:3}")
}

recreate() {
  echo "==> Recreating $1"
  sql -e "DROP DATABASE IF EXISTS \`$1\`; CREATE DATABASE \`$1\`;"
}

# load_seed <database> <file>
load_seed() { sql --default-character-set=utf8mb4 "$1" <"$2"; }

# invariants <database>
invariants() {
  local result status
  echo "==> ops/money-invariants.sql on $1"
  result="$(sql --batch "$1" <"$ROOT/ops/money-invariants.sql")"
  echo "$result"
  status="$(printf '%s\n' "$result" | awk -F'\t' 'NR == 2 { print $1 }')"
  if [ "$status" != OK ]; then
    echo "money invariants on $1: status '$status' (expected OK)" >&2
    exit 1
  fi
}

BASE_DIR="$(mktemp -d)"
trap 'rm -rf "$BASE_DIR"' EXIT

BASE_MIGRATIONS=""
if git -C "$ROOT" cat-file -e "$BASE_REF:$MIGRATIONS" 2>/dev/null; then
  git -C "$ROOT" archive "$BASE_REF" "$MIGRATIONS" | tar -x -C "$BASE_DIR"
  # The guard emits filenames for pinned historical corrections, including
  # staging-only V40/V41 withdrawal. This scratch archive models a restored
  # pre-namespace database, not an in-place rollback of an applied V40 schema.
  # The real database and its Flyway history are never repaired.
  while IFS= read -r migration; do
    if [ -n "$migration" ]; then rm -- "$BASE_DIR/$MIGRATIONS/$migration"; fi
  done <<<"$BASE_EXCLUDES"
  BASE_MIGRATIONS="$BASE_DIR/$MIGRATIONS"
fi

# The base's own copy of the seed: it was written for the base's schema, and
# this checkout's copy may name columns the base does not have yet. The pinned
# pre-cutover base stops at V15, long before the seed's tables existed.
BASE_SEED=""
if [ -z "$BASE_TARGET" ] && git -C "$ROOT" cat-file -e "$BASE_REF:$SEED" 2>/dev/null; then
  git -C "$ROOT" show "$BASE_REF:$SEED" >"$BASE_DIR/base-seed.sql"
  BASE_SEED="$BASE_DIR/base-seed.sql"
fi

# upgrade <database> [seed file]
# The base's migrations, the seed if one is given, this checkout's migrations,
# then flywayValidate and the money invariants.
upgrade() {
  recreate "$1"
  if [ -n "$BASE_MIGRATIONS" ]; then
    echo "==> Migrating $1 with $BASE_REF's migrations ($(find "$BASE_MIGRATIONS" -name "*.sql" | wc -l) files)"
    flyway_on "$1" flywayMigrate -PflywayLocations="filesystem:$BASE_MIGRATIONS" "${BASE_TARGET_ARGS[@]}"
  else
    echo "==> $BASE_REF has no $MIGRATIONS; upgrading $1 from an empty database"
  fi
  if [ -n "${2:-}" ]; then
    echo "==> Loading $BASE_REF's dirty-data seed into $1"
    load_seed "$1" "$2"
  fi
  echo "==> Migrating $1 with this checkout's migrations"
  flyway_on "$1" flywayMigrate
  echo "==> flywayValidate on $1"
  flyway_on "$1" flywayValidate
  invariants "$1"
}

# Without the seed first. $DB_NAME outlives this script: the CI steps after it
# read the schema from it, and one of them refuses a database with players in it.
upgrade "$DB_NAME"
flyway_on "$DB_NAME" flywayInfo

if [ -n "$BASE_SEED" ]; then
  upgrade "$DIRTY_DB" "$BASE_SEED"
  sql -e "DROP DATABASE IF EXISTS \`$DIRTY_DB\`;"
else
  echo "==> $BASE_REF has no dirty-data seed for this upgrade; no seeded database is upgraded"
fi

# This checkout's seed must load on this checkout's schema: it is the data the
# next change will be upgraded over.
recreate "$SEED_DB"
echo "==> Migrating $SEED_DB with this checkout's migrations"
flyway_on "$SEED_DB" flywayMigrate
echo "==> Loading this checkout's dirty-data seed"
load_seed "$SEED_DB" "$ROOT/$SEED"
invariants "$SEED_DB"

# The withdrawn V40 as the next migration over that seed. It passed this test
# when the test migrated an empty database, then refused to install on real data.
CANARY_DIR="$BASE_DIR/canary"
mkdir "$CANARY_DIR"
cp "$ROOT/$MIGRATIONS"/*.sql "$CANARY_DIR/"
latest=0
for migration in "$CANARY_DIR"/V*__*.sql; do
  version="${migration##*/V}"
  version="${version%%__*}"
  if [ "$version" -gt "$latest" ]; then latest="$version"; fi
done
cp "$ROOT/$FIXTURES/withdrawn-namespace/V40__global_name_namespace.sql" \
   "$CANARY_DIR/V$((latest + 1))__withdrawn_global_name_namespace.sql"
echo "==> Replaying the withdrawn V40 as V$((latest + 1)) over the seed: it must be refused"
if canary_output="$(flyway_on "$SEED_DB" flywayMigrate -PflywayLocations="filesystem:$CANARY_DIR" 2>&1)"; then
  printf '%s\n' "$canary_output" | tail -n 20
  echo "The withdrawn V40 applied over the dirty-data seed. The seed no longer holds the data that migration refused; restore it." >&2
  exit 1
fi
if ! grep -q 'PAR-501: ' <<<"$canary_output"; then
  printf '%s\n' "$canary_output" | tail -n 40
  echo "The withdrawn V40 failed, but not on its preflight. Check the fixture still fits the schema." >&2
  exit 1
fi
grep -m1 -o 'PAR-501: [^"]*' <<<"$canary_output" | sed 's/^/    refused with: /'
sql -e "DROP DATABASE IF EXISTS \`$SEED_DB\`;"

echo "Upgrade from $BASE_REF OK."
