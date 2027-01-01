# Database & schema

## One schema, one owner

The whole economy shares **one database**, and its schema has a single owner:
**`economy-flyway`**. Every component — the Treasury and Business plugins, the REST
API, the explorer — points at the same MariaDB and agrees on that schema.

- The schema is a series of versioned **Flyway migrations**:
  `economy-flyway/src/main/resources/db/migration/V<n>__*.sql`.
- **All** schema changes are new migrations. Don't hand-edit a live schema, and
  don't treat the `schema.sql` snapshots that exist inside other projects as
  authoritative — those are derived test fixtures or stale copies.
- A merged `V<n>` script is never edited, renamed or deleted, and a new one takes
  the next free version. CI enforces both
  ([`check-migrations.mjs`](../economy-flyway/scripts/check-migrations.mjs)) and
  upgrade-tests every change from the previous schema (see
  [ci-cd.md](ci-cd.md#migration-safety)).
- Treasury applies the migrations at startup with the MariaDB driver
  (`jdbc:mariadb://`, `SchemaMigrator`). Only the Gradle Flyway tasks (local
  rehearsals, CI and the dev-server agent) run with `mysql-connector-j` on
  their classpath (wire-compatible with MariaDB).

## Migrations must be safe to merge

A merge to `main` stages the plugin jars to production, and Treasury applies
pending migrations at the next server start. If one fails, Treasury stops the
server. An older jar refuses a schema newer than itself, so putting the previous
jars back does not help. A migration therefore has to be safe from the moment it
merges:

- **It installs on any data.** Production holds rows the applications would not
  create today, such as one name shared by a player, a firm and a government
  account. A migration must not assume existing rows are clean, and must never
  fail on purpose: no preflight that raises an error, no unique index or
  constraint over existing rows that some of them break. Prefer migrations that
  only add empty tables, columns with defaults, flag rows and triggers, and
  leave existing rows alone. V40 checked for name clashes before installing,
  found them, and had to be [withdrawn](name-namespace.md#v40-and-v41-withdrawn).
- **It changes no behaviour by itself.** New behaviour, enforcement included,
  waits behind a [release flag](feature-flags.md) that the migration inserts
  switched off. A trigger reads its flag first and does nothing while it is off.
- **It is never withdrawn.** A migration that turns out wrong is switched off
  by its flag and corrected by a later migration. Deleting an applied script is
  not an option.

Prefer a pull request that contains the migration and nothing else. The code
that uses it can then be reverted without touching Flyway history.

Bringing existing rows in line is separate work: staff do it through a reviewed
tool, one audited change at a time. A migration does not do it on the way in.

CI checks the first rule. The [upgrade test](ci-cd.md#migration-safety) loads
[`fixtures/dirty-data/seed.sql`](../economy-flyway/scripts/fixtures/dirty-data/seed.sql)
(name clashes of every kind, blank and padded names, money in the ledger) before
it applies new migrations, and replays the withdrawn V40 over the same rows to
prove they still refuse it. When production turns out to hold a shape of data
the seed lacks, add it to the seed.

Before merging a migration, also apply it to a fresh copy of production (see
the [staging refresh runbook](../ops/dev-server/staging-refresh.md)) and put the
result in the pull request: row counts and
[`ops/money-invariants.sql`](../ops/money-invariants.sql) before and after, and
a clean server start.

## Firm names

V33 adds `name_released` (default false) and a generated `reserved_display_name`
with a unique index. Both active and archived firms reserve their names until an
administrator runs `/business admin releasename <firmId>`. The atomic update only
releases archived firms. The generated value becomes NULL only when a firm is both
archived and explicitly released; active names are always protected by the index.
Existing archived firms stay reserved when the migration runs.

Archived rows retain their original `display_name`. Name lookups prefer the active
firm, then an unreleased archived firm, then the most recently created released
firm. Numeric IDs remain the unambiguous way to access older firms and resume a
disband. Release changes no account links, balances or ownership.

Deploy V33 together with the Business plugin, REST API and Explorer changes:
older application versions assume names identify a single row even across archives.

## Name namespace (V69, PAR-501)

V69 adds `name_claims`, `name_claim_events`, two procedures and nine triggers
on `economy_players`, `firm` and `accounts`, behind two flags that start off:
`economy.name_claims` records who holds each name and logs what a shared
namespace would refuse, and `economy.name_namespace` also refuses a firm or
government account that takes a held name. With both off, every write behaves
as it did before V69. The rules, the rollout and the operating notes are in
[Name namespace](name-namespace.md).

Existing per-table uniqueness rules are unchanged. V69 has no backfill and no
check of existing names: `name_claims` fills as names are written.

V40 and V41, the earlier attempt, have been withdrawn; versions 40 and 41 are
retired. A staging database that applied them must be rebuilt from a pre-V40
backup; see [the withdrawal notes](name-namespace.md#v40-and-v41-withdrawn).
That is a narrowly pinned exception to migration immutability, not a general
permission to delete deployed migrations.

## Cross-kind name collision inventory (PAR-501)

[`ops/name-collision-inventory.sql`](../ops/name-collision-inventory.sql) is a
read-only candidate inventory for a consistent restored database snapshot migrated
through V35 or later. It compares accounts, firms, the unified player directory,
and current/historical shop alias reservations. It includes archived accounts,
released firms and same-owner pairs so a reviewer can make explicit lifecycle and
projection decisions rather than hide them behind implicit exemptions.

Each pair includes IDs, original spelling, owner UUIDs and lifecycle flags. The
`comparison_basis` column distinguishes existing `utf8mb4_unicode_ci` equality
from additional candidates that match only after trimming surrounding ASCII
spaces. This is an informational comparison; enforcement waits behind the
[V69 flags](name-namespace.md). Punctuation
is significant; blocked-term filtering is not used as a uniqueness rule. Null
account display names are omitted because they do not identify a name claim.

The script neither enforces uniqueness nor selects remediation winners. It can
produce a large result and compare many pairs: run it on a restored snapshot,
not as a frequent live check. A clean result does not by itself approve remediation or remove the
[projection and lifecycle rules](name-namespace.md). Review collisions by immutable IDs before
any enforcement migration; do not merge, rename or reroute balances automatically.

## Why the database owns balances

Balances live in a **materialized table maintained by database triggers**, not by
application code. Two independent writers post to the ledger — the Treasury plugin
(in-process) and `treasury-rest-api` (over HTTP) — so letting either compute
balances would race. Having MariaDB fold postings into the materialized balance
keeps it consistent under any mix of writers. Keep this in mind when writing
migrations that touch ledger tables or their triggers.

`ledger_txn_volume` (V36) is maintained the same way: one row per transaction
with its settlement time and the sum of its positive postings, so the explorer's
time-window aggregates scan one covering index instead of joining
`ledger_txns` to `ledger_postings`. Its triggers only lock the row of the
transaction being written. Don't replace it with shared rollup rows (per hour or
per day): every transfer would contend for the same row, and taking it after the
ascending `FOR UPDATE` balance locks in `LedgerServiceImpl` can deadlock.

## Explorer rollups (V43, PAR-532)

The explorer's daily aggregates live in `explorer_rollup_*` and
`explorer_snapshot_wealth_day`. They are derived data: no trigger maintains
them, and every row can be deleted and recomputed from the ledger. A worker
inside the explorer's own Node process (`economy-explorer/lib/rollup/`) writes
them; nothing else does.

- **One leader.** Each pod tries a Redis lease, `ee:<tenant>:rollup:leader`
  (`SET NX PX 30000`, renewed every 10 s, released on shutdown). Only the
  holder runs the worker. Without `REDIS_HOST` the single process always leads.
  `ROLLUP_WORKER=off` disables it; it is off under Vitest and the e2e server
  unless set to `on`.
- **Whole-day recompute.** Every step deletes one UTC day of one table and
  re-inserts it with a single `INSERT … SELECT … GROUP BY`, in one transaction.
  The worker's own two-connection pool runs `READ COMMITTED` with
  `time_zone = '+00:00'` and a 300 s statement timeout
  (`ROLLUP_DB_STMT_TIMEOUT_S`). `READ COMMITTED` matters: InnoDB then reads the
  ledger as a consistent snapshot, without the shared next-key locks that would
  make ledger writers wait.
- **Privileges.** The worker needs `SELECT` on the ledger and economy tables
  and `SELECT, INSERT, UPDATE, DELETE` on `explorer_*`, nothing else: no
  temporary tables, DDL or locks. `pair_month` keeps its touched-account set in
  Node and sends it back in `IN` lists of 1,000. `rollup.test.ts` runs the worker
  as a user with exactly those grants.
- **Schedule.** Tuned for the shared production database; every interval is an
  environment variable (see `.env.example`).
  - Every tick (`ROLLUP_TICK_MS`, default 5 minutes, so rollups lag by at most
    about 5 minutes): today, plus any days a job
    missed (each job from its own coverage, oldest first, at most 7 days per job
    per tick and nothing new started after one tick's length). A job whose day
    failed skips its later days until that day succeeds.
  - Yesterday is recomputed every tick only for the first hour after 00:00 UTC
    (`ROLLUP_YESTERDAY_WINDOW_MS`, default 60 min), while late settlements and
    the tail of the day land, then once more to finalise it.
  - Wealth is snapshotted at most every 15 minutes (`ROLLUP_WEALTH_EVERY_MS`);
    today's row is refreshed in place.
  - Once a night (after 00:15 UTC): today-8..today-2, which absorbs late
    `settlement_time` changes. A change to day D after its first-hour window is
    picked up by the nightly pass on D+2. The pass is complete once every step
    was attempted; a failed job-day is retried on later ticks on its own (up to
    8 a tick) until it succeeds, and the pass is not repeated.
  - In the rest of each tick: backfill, newest-first, one day per transaction,
    pausing `ROLLUP_BACKFILL_PAUSE_MS` (default 250 ms) between days.
- **Coverage.** `explorer_rollup_coverage(job, from_day, to_day,
  history_complete)` is the contiguous range each job has computed, so a
  restart resumes where it stopped. Readers in `lib/services/rollup.ts` return
  only covered days and report the coverage, so a page can say "covered back to
  <date>" instead of running a slow live query.
- **Run log.** `explorer_rollup_run` has one row per step (job, day, rows,
  error), pruned after 7 days. `/healthz?rollup=1` reports staleness (no
  successful step in 10 minutes, or any job whose coverage ends before
  yesterday, listed in `behindJobs`) and coverage, and still returns 200.
  `/metrics` adds `explorer_rollup_step_seconds{job,pass}`,
  `explorer_rollup_steps_total{job,pass,outcome}`,
  `explorer_rollup_last_success_timestamp_seconds{job}`,
  `explorer_rollup_leader`, `explorer_rollup_backfill_days_remaining{job}` and
  `explorer_rollup_days_behind{job}`. Alert per job on
  `time() - explorer_rollup_last_success_timestamp_seconds{job=...}` and on
  `explorer_rollup_days_behind{job=...} > 1`, because the newest success across
  all jobs stays fresh while one job fails;
  rollup queries appear in `explorer_db_query_seconds` as `fn="rollup:<job>"`.
- **Counterparties** are monthly (`explorer_rollup_pair_month`). The worker
  stages them per day in `explorer_rollup_pair_day`, so recomputing a day
  re-sums only the touched accounts' month rows instead of rescanning a month of
  ledger. Staged days are pruned once their month can no longer change.
- **Categories** are not stored: rows keep `plugin_key` and `tax_kind` (plus
  counterparty type and an internal-transfer flag), and `lib/categories.ts`
  maps them at read time. Changing the taxonomy never needs a backfill.

## Government workspace tables (V45, PAR-539)

- `explorer_gov_unit` / `explorer_gov_unit_account` group GOVERNMENT accounts
  into units for `/gov`. A presentation grouping only: scope stays RBAC
  (`government.read[.all]`) plus ReBAC (`account_read_access_web`), decided in
  one place, `lib/services/governmentScope.ts` (the relationship predicate is
  `governmentRelationship` in `lib/sql/government.ts`, which the top bar's
  Government entry also uses). An account is in at most one unit
  (`uq_gov_unit_account`); deleting a parent unit sets its children's parent to
  NULL.
- `explorer_watchlist(viewer_uuid_bin, account_id)` is the compliance
  watchlist, per player.
- V45 also seeds `government.audit.read` (government, admin),
  `gov_units.manage` (admin) and a `compliance` role attached to nobody.
- `/gov` aggregates read the rollups. Its top-N lists (largest movements, tax
  payers, officials, payroll runs and recipients, the audit feed) read the
  ledger inside a txn_id window of at most 31 days: `txnIdAt()` finds the first
  transaction settled at a time on `idx_ledger_settle_time`, and postings are
  then walked on `idx_postings_account_txn_amount`. This relies on txn ids being
  assigned in settlement order.

## Treasury Wrapped (V68, PAR-654)

`treasury_wrapped` holds one frozen year-end recap per player and edition, where
the edition is the calendar year the recap looks back on. An operator script
(`ops/wrapped`) seeds an edition from the rollups above and the ChestShop sale
log, so `/treasury wrapped` reads one row by primary key and does no ledger work.

- **Derived, apart from one column.** `facts` (the figures), `captions` (the
  closing lines a language model wrote, NULL for players who get the fixed lines)
  and `recap` (the screens Treasury shows, already worded and formatted) are JSON
  the script can rebuild, so an edition can be deleted and seeded again.
  `opened_at` is the exception: Treasury sets it when the player first opens the
  recap, and the script never changes it.
- **No foreign keys.** `account_id` is the PERSONAL account that was summarised.
  A recap is a record of the year and must not block, or be removed by, a later
  change to that account.
- **Release.** V68 registers `treasury.wrapped`, disabled. Nothing reads or
  writes the table until an edition has been seeded and the flag enabled.
- **Who has a row.** Players seen in the last 90 days of the season, under a
  real name, whose personal account moved money in it. Running the script again
  removes the rows of players who no longer qualify.
- **The season travels with the figures.** `facts.season` records the dates and
  thresholds a row was built with, so a later step reads them from the row and
  not from its own options.
- **Read the JSON columns as text.** MariaDB reports a column with a
  `JSON_VALID` check as JSON, and some drivers hand it back already parsed
  (mysql2 does). The script compares and writes back the stored text, so it asks
  the driver for strings.
- **Runbook and format.** `ops/wrapped/README.md` is the operator runbook. The
  `recap` format is described at the top of `ops/wrapped/lib/recap.mjs`.

## Business Wrapped (V78, PAR-657)

`business_wrapped` is the firm counterpart of `treasury_wrapped`: one frozen
year-end recap per firm and edition, seeded by `ops/wrapped` and shown by
`/firm wrapped`. `facts`, `captions`, `recap` and `built_at` mean what they mean
in `treasury_wrapped`.

- **Opened per reader.** A firm's recap is read by everyone currently employed
  there, so `business_wrapped_opened` holds one row per firm, edition and player
  who has opened it. The Business plugin writes it and the script never does, so
  reseeding an edition does not start the reminders again.
- **The firm's money only.** A recap summarises the firm's own accounts. No
  figure in it is added to a player's, or a player's to it.
- **No foreign keys.** `firm_id` is a record of the year and must not block, or
  be removed by, a later change to the firm.
- **Release.** V78 registers `business.wrapped`, disabled. Nothing reads or
  writes either table until an edition has been seeded and the flag enabled.

## Tax side table (V72, ADT-248)

`ledger_txns.tax_kind` is a virtual column that classifies a txn as tax by
matching its plugin system and message text (V38, redefined by V51). Changing
an indexed virtual column's expression rebuilds `ledger_txns` while Treasury
applies migrations at server start, so the column is frozen:
`economy-flyway/scripts/check-migrations.mjs` rejects a migration after V71
that alters it.

`ledger_txn_tax` records the classification when the tax is collected instead:
`txn_id` (primary key, foreign key to `ledger_txns`), `tax_kind` (`personal`,
`corporate`, `income` or `sales`, the values the virtual column produces),
`bracket_key` (`floor:ceiling:rate`, NULL when the tax has no bracket) and
`settlement_time`, with an index on `(tax_kind, settlement_time)`.

- **Writer.** `TaxApiImpl.collectTax` passes the kind to
  `LedgerService.transferTaxChecked`, which inserts the row in the same
  transaction as the transfer. The kind comes from the `taxType` and plugin
  system of the `TaxCollection`, never from the message. `TaxCollection.bracketKey`
  carries the bracket; the personal and corporate balance taxes set it.
  A `taxType` outside the four below records nothing.

  | `taxType` | plugin system | `tax_kind` |
  |---|---|---|
  | `personal-balance-tax` | `treasury` | `personal` |
  | `balance_tax` | `business` | `corporate` |
  | `source-income-tax` | `treasury` | `income` |
  | `chestshop-sales-tax` | `ChestShop` | `sales` |

- **Release.** V72 registers `treasury.tax_side_table`, disabled. While it is
  off nothing is written and nothing reads the table, so applying V72 changes no
  behaviour. A replayed collection (same dedup key) writes no second row.
- **Copied time.** `settlement_time` is copied from `ledger_txns` when the tax is
  collected. A hand correction to `ledger_txns.settlement_time` must update
  `ledger_txn_tax` too; there is no trigger.
- **A failed insert never fails the tax.** If the row cannot be written, the tax
  still commits, the failure is logged at ERROR with the txn id and kind, and the
  backfill fills the missing row. A `bracket_key` over 255 characters is stored as
  NULL with a WARN.
- **Not done yet.** The table starts empty. Backfilling history (from
  `idx_ledger_tax_kind_time`, in chunks inside the Explorer rollup worker) and
  moving the Explorer readers to the table come after the flag is on, as do
  dropping `tax_kind` and lifting the freeze in the migration that drops it.
  Rows written before the flag is on do not exist, so turn the flag on before
  the backfill, then backfill what is missing.

## Deploying a schema change

Plugin releases are staged on `main` merges and **migrated by Treasury on next
server startup**, before economy services are published. There is no separate
migration workflow. SQL remains in `economy-flyway`; Treasury bundles it
unchanged and preserves the existing history. See
[production staging](ci-cd.md#production-plugin-staging-on-merge) for target
configuration, migration credentials, startup failures and shared-service ordering.

`SchemaMigrator` (`treasury/.../startup/SchemaMigrator.java`) builds the Flyway
configuration that `Treasury.onEnable` runs before it creates the connection pool
or any service:

- It reads the same `flyway_schema_history` table and the bundled
  `classpath:db/migration` scripts, with `validateOnMigrate` on. An applied
  script whose checksum differs, or a database newer than the bundled scripts,
  fails startup.
- It never baselines, runs out of order, repairs or cleans.
- It connects as `database.migrations.username` / `password` when both are set,
  otherwise as the application user. Setting only one of the two is a
  configuration error.
- It logs `Economy schema ready: <n> migration(s) applied.` once migration finishes.

For a rehearsal or a deliberate recovery, run the Gradle tasks yourself against
a restored copy or the target, with `FLYWAY_URL`, `FLYWAY_USER` and
`FLYWAY_PASSWORD` set (the tasks refuse the unconfigured defaults for those three).
Set `FLYWAY_SCHEMA` too: when it is unset the tasks use the schema `economy`.

```bash
sh ./gradlew :economy-flyway:flywayInfo      # the plan
sh ./gradlew :economy-flyway:flywayValidate '-Dflyway.ignoreMigrationPatterns=*:pending'  # fails on drift
sh ./gradlew :economy-flyway:flywayMigrate
```

`flywayInfo` never fails on pending migrations. `flywayValidate` fails on pending
migrations unless it is given `-Dflyway.ignoreMigrationPatterns=*:pending` as above;
with it, it fails only on checksum drift or a missing applied script. Run them from the checkout of the release
revision, because the tasks use that checkout's migrations. Pass
`-Pbaseline=true` only for a database that has no Flyway history, and
`-PflywayCleanEnabled=true` only for a disposable copy.

> [!IMPORTANT]
> Applying the schema and deploying the code are **separate, unsynchronised**
> steps: images roll out on merge to `main`, plugins on a server restart, and
> migrations on the next server startup. A migration that drops or
> renames something the running code still uses therefore needs a planned
> stop — see the **[release runbook](release-runbook.md)** for the full order
> of operations (backup → stop → migrate → deploy → verify → rollback).

## Local development

To refresh the local DemocracyCraft clone from production data, follow the
[staging database refresh runbook](../ops/dev-server/staging-refresh.md).
It covers the economy, ChestShop, Realty and LuckPerms databases, sanitization, writer
quiescence, migration verification and rollback snapshots.

For running services or full integration tests locally you need a MariaDB. Two
options:

- Point at a local MariaDB/MySQL you run yourself, applying the migrations with
  `./gradlew :economy-flyway:flywayMigrate` (configure the Flyway connection
  properties first).
- For JVM **integration tests**, you don't need to install anything — MariaDB4j
  unpacks and runs an embedded MariaDB and applies the schema automatically (see
  [build-and-test.md](build-and-test.md)).

## Tenancy

The same schema and images serve multiple servers (e.g. `democracycraft`,
`statecraft` and `businesscraft`). Tenanting is **configuration only** — a different database
URL/schema and secrets per environment — not a code or schema fork. The
`democracycraft` / `statecraft` / `businesscraft` names you'll see in `economy-explorer` and the
deploy workflows are these tenant identities; treat them as infrastructure, not
branding.

## Account read access — single source of truth

"Who may read an account's history/balance" is decided over the `account_access`
table (the ordered scale `VIEWER < MEMBER < AUTHORIZER`, soft-deleted via
`removed_at`). That rule used to be hand-restated in every client and had drifted,
so it lives in two **named SQL views** (created in `V22`, last rebuilt in `V61`)
that all consumers read instead of re-writing the level filter:

| View | Rule | Consumed by |
|---|---|---|
| `account_read_access_api` | `effective_account_access` rows at `MEMBER` / `AUTHORIZER` | `treasury-rest-api`, `treasury` plugin |
| `account_read_access_web` | every `effective_account_access` row (`VIEWER` too), plus the two branches below | `economy-explorer` |

`effective_account_access` is the mode switch. While the
`business.permissions.enabled` flag is off (the `firm_permission_mode` view) it is
the stored, non-removed `account_access` grants. While it is on, stored grants on
firm accounts are replaced by `firm_treasury_access`, which is derived from the
firm's proprietor and its employees' role permissions (`money.authorize`,
`money.spend`, `finance.read`); `VIEWER` grants and grants on non-firm accounts
are kept. The web view adds two more branches on top of that:

- **LuckPerms groups** (V30): members of a group with an `account_group_access`
  row, from `explorer_lp_group_member` rows synced within the last hour.
- **Firm finance** (V30, V48, V61): the proprietor and the employees allowed to read
  the firm's finances (`firm_financial_access_web`) see every account still linked
  to the firm; links with `removed_at` set are excluded (V48). With the flag off,
  that means employees whose role has the legacy `FINANCIAL` or `ADMIN`
  permission; with it on, the `firm_treasury_access` subjects.

Comments in applied migrations that no longer match the schema (they are not
edited, because applied scripts never change):

- `V1` says every foreign key into accounts and ledger transactions is
  `ON DELETE RESTRICT`. `ledger_postings.fk_post_txn`, `account_balances_mat`,
  `account_access` (V18) and the `api_keys` account and firm links cascade
  instead. `V71` adds triggers that refuse `DELETE` on `ledger_txns` and
  `ledger_postings`, and a change to a posting's account, transaction or amount
  (SQLSTATE `45000`), while the feature flag `treasury.ledger_append_only` is on.
  The flag is registered off. Turn it off before a hand correction of the ledger.
  Deleting a taxed txn by hand also needs its `ledger_txn_tax` row deleted first
  (V72), because of the foreign key.
- `V18` says the `level` ENUM supports `>=` checks. A comparison against a
  level name does not rank the levels (it compares the names as strings), so
  select levels with an explicit `IN` list or use the views.
- `V13` says revoking a key cascades its subscriptions away. Revocation sets the
  `revoked` flag; only deleting the `api_keys` row cascades.
- `api_keys.token` has been `NULL` for every row since `V23`; dropping the column
  would be a new migration.

The two surfaces are **deliberately different**: the public REST API and in-game
plugin are strict (a read-only `VIEWER` is not a member), while the web explorer
also lets a `VIEWER` read — that's the government department-secretary case
(PAR-237). The OWNER path is checked separately by each caller (the owner isn't
necessarily an `account_access` row), so it isn't folded into the views. Change
the rule in `V<n>`, not in a mapper or a Kysely query — cross-side conformance
tests guard it (`MembershipAccessIT`, `MembershipServiceIT`, the explorer
integration suite).

## Published config — `economy_config`

Config files stay the source of truth for plugin tunables, but some of them (tax
rates first) are shown to players, and hand-copied numbers in the docs drift. So
the owning plugin **publishes** the values it is applying into `economy_config`
(`V32`) on every start and reload, and readers display them from there (PAR-80):

| Writer | Keys | Read by |
|---|---|---|
| Treasury (`ConfigPublishService`, owner `treasury`) | `tax.balance.{enabled,brackets}`, `tax.source-income-tax.{enabled,default-rate,plugin-rates}` | explorer docs live blocks (`/api/docs/tax-rates`), REST `GET /api/v1/config/tax` |

- One row per setting: `value_type` is `BOOLEAN`, `DECIMAL` or `JSON`; decimals are
  plain strings at their configured scale. The JSON shapes are documented on
  `ConfigPublishService`.
- `updated_at` only moves when a value changes, so it means "in effect since".
- A writer deletes its own (`owner`) keys it no longer publishes; it never touches
  another owner's rows.
- **Nothing reads this table to decide behaviour.** It is a display copy; the plugin
  keeps using its in-memory config. Publishing is fail-open: a failed write logs a
  warning and the plugin starts anyway.

To publish another setting, add the key in the owning plugin's publisher and teach
the reader to display it. In the explorer docs, a page shows it with a fenced
` ```live ` block naming the widget (see `lib/docsLive.ts`); the docs stay
statically generated and the `LiveDocBlocks` client component fills the block from
the running server.

## Rollback

There is no automated rollback. The canonical recovery path is **restore from the
pre-deploy backup**: pause economy-touching services, restore, fix the migration,
re-run. This is deliberate — half-applied schema migrations have too many failure
modes to automate safely. The step-by-step version is in the
[release runbook](release-runbook.md#rollback).

## ChestShop remaining space

V25 added `chestshop_shop.estimated_capacity`: remaining free room for the shop
item in units, not total container capacity. ChestShop captures empty-slot space
and matching partial-stack headroom alongside stock on create, trade and inventory
refresh, respecting item and container stack limits. NULL means unknown or an
admin/infinite shop; zero means full. `/find` already uses this column.

The public REST shop DTO exposes it as `currentSpace` (including item-detail
shop offers), and the explorer as `current_space`. Both use `stock_at` as the
observation timestamp. PAR-17 reuses V25 and the existing MarketApi capture path;
no duplicate `current_space` database column or new migration is needed.

### V38 collision reconciliation (2026-10-22)

Three independently merged branches used V38. Taxation retains V38 and employment
history is V39. The global namespace was initially renumbered to V40, then
withdrawn together with V41 before production deployment. Staging must be rebuilt
from a pre-V40 backup. The migration guard pins these historical exceptions to
exact source trees and SQL blobs; normal migration history remains immutable.
