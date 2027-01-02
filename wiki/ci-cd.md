# CI / CD

All automation lives at the repo root in **`.github/`** — GitHub only reads
workflows from the root, which is the natural home in a monorepo. One workflow,
**`ci.yml`**, gates every pull request and every push to `main`; the
rest publish, deploy or operate on the database.

## The CI pipeline (`ci.yml`)

Runs on pull requests to `main`, pushes to them, nightly (03:23 UTC)
and on demand (*Run workflow*, with an optional live-suite test filter and
migration base ref).

| Job | What it runs | When |
|---|---|---|
| `JVM` | `./gradlew build --parallel --continue -Pci=true` — every project's `check` plus `assemble`, including Error Prone/NullAway, Spotless, ArchUnit and the coverage ratchets — against one **MariaDB 10.11** service with a database per suite. Full-history checkout so Spotless can ratchet against `origin/main`. Publishes JUnit results as a check. | always |
| `JVM on MariaDB 11.8` | The same workflow running only the `test` tasks of the four database-backed projects (Treasury, Business, TreasuryAPI, the REST API) against **MariaDB 11.8**. Newer versions change defaults: 11.6 turned on `innodb_snapshot_isolation`, which made concurrent transfers fail. | always |
| `Coverage comment` | Comments Treasury's and Business's JaCoCo coverage on the PR. Advisory: the line + branch ratchets are `jacocoTestCoverageVerification` in their builds and already ran in `JVM`. | PRs |
| `Mutation testing` | PIT (`:common`, `:treasury`, `:business`, `:treasury-api-plugin`, `:chestshop` `pitest`), each module failing under its `mutationThreshold`. PR and push runs are incremental and the nightly run analyses every mutant (below). Reports are uploaded as `pitest-reports`. | as `Integration`; nightly always in full |
| `REST API contract` | `oasdiff breaking` between the base branch's and this PR's `treasury-rest-api/openapi/openapi.json`; fails on breaking changes unless the PR has the `api-breaking-change` label. | PRs |
| `Explorer` | `explorer-check.yml`: typecheck, lint, a report-only `knip` step for unused files, exports and dependencies (`economy-explorer/knip.json`; it never fails the run), vitest with coverage thresholds (all of this once on MariaDB 10.11 and once on 11.8), then the Playwright e2e suite including the axe accessibility scan, split across four runners (below). Flaky tests (pass only on retry) fail the run. | always; e2e only if the PR touches `economy-explorer/**` or the migrations |
| `Migrations` | The migration guard, the upgrade test, money invariants and the kysely schema-drift check (below). | always |
| `Integration (live server)` | `ops/integration/run.sh`: a real Paper server with this commit's plugins, the REST API and a migrated MariaDB, driven by the suite in `integration-tests/`, split across up to 16 runners (below). | always, except PRs that touch none of the plugins, REST API, `common`, migrations, build files or the suite |
| `ci-gate` | Fails if any job above failed or was cancelled; skipped jobs are fine. | always |

**`ci-gate` is the one required status check** for branch protection. Required
checks can't be path-filtered, so the expensive jobs skip themselves instead and
`ci-gate` treats a skip as a pass. When you add a job to `ci.yml`, add it to
`ci-gate`'s `needs`, or it gates nothing.

PR runs are cancelled when a newer commit is pushed to the PR; runs on
`main` never is.

### Split suites

The two slowest suites each run on several runners at once, so a run takes as
long as one shard rather than the whole suite. Every shard is a complete stack of
its own, and a failing shard does not stop the others.

**Live integration suite.** Its test classes run one after another against one
Paper server, and they assume they are alone on it, so they cannot share a server
in parallel. Instead the `Changed paths and shard plan` job runs
`ops/integration/shards.mjs`, which deals every class of the suite to exactly
one shard, and each `Integration (live server) (n)` job runs
`ops/integration/run.sh` with its own list:

- The classes are balanced by the durations in `ops/integration/test-timings.json`.
  A class missing from that file gets a default weight, so out-of-date timings
  make the shards uneven but never drop a test.
- The number of shards follows the selected test time, so a PR's
  [affected-test selection](../integration-tests/README.md#affected-tests-in-ci)
  gets fewer than a full run. A shard is planned for every two minutes of tests,
  because each one spends about that long building and booting before its first
  test. No shard is planned lighter than the longest selected class, because the
  shard holding that class cannot finish any sooner. A run never gets more than 16.
- A full run currently gets 14 shards of about 145 seconds of tests each, which is
  the length of the longest class, `restapi.WebhookRetryTest`.
- A manual `test_filter` that is not a class or a package (`*PayCommandTest`, a
  method) is passed to Gradle as it is, on a single runner.
- Each shard uploads its logs and reports as `integration-tests-<n>`.

To run a shard as CI does, for example when a test only fails alongside the
others in it:

```bash
node ops/integration/shards.mjs plan            # the shards and their sizes
node ops/integration/shards.mjs plan --shard 3 | xargs bash ops/integration/run.sh --
```

Refresh the timings when the plan printed by the `Changed paths and shard plan`
job has drifted apart, or after adding a batch of slow tests. Take them from a
full run (a push to `main` or the nightly):

```bash
gh run download <run-id> -p 'integration-tests-*' -D /tmp/live-reports
node ops/integration/shards.mjs timings /tmp/live-reports
```

**Playwright suite.** `explorer-check.yml` runs it as `playwright (1)` to `(4)`
with Playwright's own `--shard`: the desktop and phone tests are divided between
the shards, and the two setup projects they depend on run on every one. A failed
shard uploads its report as `economy-explorer-playwright-<n>`. To change the
number of shards, change the job's matrix.

A full run now has about 22 jobs running at once, and CodeQL's four beside them.
Jobs beyond the account's limit for concurrent runners queue; they do not fail.

### Mutation testing history

PIT can reuse a mutant's previous result when neither its class nor the tests
covering it changed. Each analysis writes a history file, and the build keeps a
copy outside `build/` as the starting point of the next one (the reasons are in
`io.paradaux.mutation-testing-conventions`). CI caches those copies
(`.gradle/pitest-history/`) under a new key for every run and restores the newest
one the ref can see: a PR's own last run, otherwise `main`'s.

- A module with no changed input is not analysed at all: its result comes from
  the Gradle build cache.
- A module with changes re-analyses only the affected mutants.
- The nightly run restores no history and passes `--rerun`, so it analyses every
  mutant and the scores cannot drift for more than a day.

Locally the same history makes a second `./gradlew :treasury:pitest` incremental.
Delete `.gradle/pitest-history/` to start from scratch; in CI, delete the
`pitest-history-*` caches (`gh cache list --key pitest-history-`), which is also
the fix if PIT ever fails to read one.

### `./gradlew check` is the contract

CI doesn't pick tasks per module: whatever `check` covers gates the merge — the
plugin and API-module tests, `:business:testWithoutCarbon` /
`testWithoutPlaceholderApi`, `:common`'s tests, and the coverage verifications.
To gate on something new, wire it into that project's `check` in Gradle; no
workflow change needed. `build` adds `assemble`, so a broken `shadowJar` or
`bootJar` also fails the PR.

The **build cache** is on (`org.gradle.caching=true` in `gradle.properties`), and
`setup-gradle` saves it from `main` runs, so an untouched module's tests are
restored rather than re-run. The **configuration cache** is not enabled: the
`copyPlugin` staging task (`io.paradaux.paper-server-conventions`) and ChestShop's
`processResources` aren't compatible with it yet.

### Database-backed tests in CI

The `JVM` job starts a **MariaDB 10.11 service** and `JVM on MariaDB 11.8` an
**11.8** one, the two majors in production. Each points every suite at its own
database, which makes the harness skip MariaDB4j (whose bundled binary needs
system libs the runner image doesn't ship):

| Suite | Variables |
|---|---|
| `treasury` | `TREASURY_TEST_JDBC_URL`, `TREASURY_TEST_DB_USER`, `TREASURY_TEST_DB_PASS` |
| `business` | `BUSINESS_TEST_JDBC_URL`, `BUSINESS_TEST_DB_USER`, `BUSINESS_TEST_DB_PASS` |
| `treasury-api-plugin` | `TREASURYAPI_TEST_JDBC_URL`, `TREASURYAPI_TEST_DB_USER`, `TREASURYAPI_TEST_DB_PASS` |
| `treasury-rest-api` | `TREASURY_REST_TEST_JDBC_URL`, `TREASURY_REST_TEST_DB_USER`, `TREASURY_REST_TEST_DB_PASS` |

The same variables let you run the suites against any local MariaDB.

Gradle counts these addresses and `TEST_MARIADB_VERSION` (which CI reads from the
server) as inputs of every test task, so cached results are only reused for the
same database. If you swap the server behind an address you have already tested,
set `TEST_MARIADB_VERSION` too or add `--rerun`.

The 11.8 job reads the Gradle cache but never saves to it, so it always runs its
tests.

### Migration safety

The `Migrations` job compares this commit against a **base ref** — the target
branch for a PR, the previous tip for a push, `HEAD^` (or the `migration_base`
input) for nightly/manual runs:

1. [`economy-flyway/scripts/check-migrations.mjs <base>`](../economy-flyway/scripts/check-migrations.mjs)
   fails if a `V*__*.sql` that exists on the base was modified, renamed or
   deleted (Flyway checksums applied scripts — write a new migration instead),
   if a file isn't named `V<n>__<snake_case>.sql` / `R__<snake_case>.sql`, if two
   share a version, or if a new version isn't the next one after the base's
   highest. Repeatable `R__` scripts may change.
2. [`economy-flyway/scripts/upgrade-test.sh <base>`](../economy-flyway/scripts/upgrade-test.sh)
   migrates a scratch database with the base's migrations, then applies this
   commit's migrations, runs `flywayValidate`, and requires
   [`ops/money-invariants.sql`](../ops/money-invariants.sql) to report `OK`.
   That database (`DB_NAME`) is left in place for the steps after it, and
   holds no rows beyond the ones migrations insert.
   The script then upgrades a second scratch database (`<DB_NAME>_dirty`) the
   same way, loading the base's
   [dirty-data seed](../economy-flyway/scripts/fixtures/dirty-data/seed.sql)
   between the two migrations. The seed holds rows a migration must survive:
   name clashes between players, firms, government accounts, plugin wallets and
   shop aliases, blank and padded names, and money in the ledger. A migration
   that only installs on clean data fails here
   ([the rules](database.md#migrations-must-be-safe-to-merge)). The seed is read
   from the base because it was written for the base's schema. A base without
   the file skips this upgrade.
   Last, the script checks the seed itself, in a third scratch database
   (`<DB_NAME>_seed`): this commit's seed must load on this commit's schema, and
   the withdrawn V40, replayed as the next migration over it, must be refused.
3. The explorer's kysely types are regenerated from the first database and the
   job fails if `economy-explorer/lib/db.generated.ts` is stale (`npm run db:codegen`
   against a migrated DB, then commit it).
4. The Treasury Wrapped seeding script's integration test runs against the same
   database. It refuses a database with players in it, which is why the seeded
   upgrade has a database of its own.

Both scripts run locally the same way, e.g.
`node economy-flyway/scripts/check-migrations.mjs origin/main` and
`DB_PORT=3306 DB_PASSWORD=… economy-flyway/scripts/upgrade-test.sh origin/main`
(it drops and recreates `DB_NAME`, default `economy_upgrade`, and drops
`<DB_NAME>_dirty` and `<DB_NAME>_seed`). It refuses a `DB_HOST` that is not
loopback and any name without an `it`, `test`, `upgrade` or `scratch` word
(`ops/integration/disposable-db.sh`), so the Explorer's `DB_NAME=economy` cannot reach it.

The pre-cutover `main` migration tree at `36d7d90` is a pinned exception:
production's release baseline is **V15**, although that tree contains pending
V16–V18. The guard permits only the exact V17/V18 corrections documented in the
[release runbook](release-runbook.md#0-before-the-window), and the upgrade test
applies that base through V15 before migrating to HEAD. Both the old tree and
the old/new migration blobs are pinned; later edits, deletions and renames still
fail. Other bases upgrade through their full migration history. No validation
is disabled and no Flyway repair is performed. A database that applied the old
V17/V18 is **not** covered by this rehearsal; the runbook's stop condition still
applies. Guard regression tests run in the Migrations job.

## Other workflows

| Workflow | Trigger | Purpose |
|---|---|---|
| `jvm-check` / `explorer-check` | `workflow_call` only | The reusable JVM and explorer test jobs. `ci.yml` calls them, and so do the publish/image workflows, so a release is gated on the same job definition as a merge. |
| `treasury-publish-api` / `business-publish-api` | authorized `[DEPLOY]` push | `jvm-check` on that API's projects, then publish the `*-api` snapshot. Development publishing requires the marker and owner identity below. |
| `ci-gate-wait` | `workflow_call` only | The reusable wait for the commit's full main-push CI and its `ci-gate` job (`ops/plugin-deploy/ci_gate.py`). `plugin-release`, `treasury-rest-api-docker` and `economy-explorer-docker` call it on `main`, and their publishing jobs depend on it. |
| `plugin-release` | every push to `main`, manual on `main` | Wait for the exact commit’s full main-push CI and `ci-gate`, publish all four plugins and both API libraries, then SFTP-stage enabled targets for their next restart. |
| `treasury-rest-api-docker` | push to `main`, authorized `[DEPLOY]` push, manual production run | `jvm-check` on `:treasury-rest-api:check`; on `main` also `ci-gate-wait`; then build and push the image to **Harbor**. `[DEPLOY]` builds do not wait for the gate. |
| `economy-explorer-docker` | push to `main`, authorized `[DEPLOY]` push, manual production run | `explorer-check`; on `main` also `ci-gate-wait`; then build and push the image to **Harbor**. `[DEPLOY]` builds do not wait for the gate. |
| `dev-server-publish` | authorized `[DEPLOY]` push | Build the plugin bundle and replace the rolling `dev-latest` prerelease, which the dev server deploys (below). |

Deployment workflows use the shared event policy instead of path filters, so
an empty `[DEPLOY]` commit can select a complete development build. Main pushes
build both production images. `ci.yml` continues to run `check` on everything.

### Conventions

- **Every `uses:` is pinned to a full commit SHA** with the release in a trailing
  comment (`uses: actions/checkout@<sha> # v4.4.0`). Dependabot bumps both
  together (`.github/dependabot.yml`).
- JVM jobs share [`.github/actions/setup-jvm`](../.github/actions/setup-jvm/action.yml)
  after `actions/checkout`: wrapper validation, Temurin 25, `setup-gradle`.
  Invoke the wrapper as `sh ./gradlew`; the committed file is executable, and `sh`
  also works on a checkout that loses the mode.
- Every job has a `timeout-minutes`, and permissions are least-privilege: the
  workflow default is `contents: read`, and jobs that write (checks, PR comments,
  releases) ask for it themselves.
- Workflow inputs and event fields go into scripts through `env:`, never by
  `${{ }}` interpolation inside `run:`.
- Validate locally with [actionlint](https://github.com/rhysd/actionlint) (with
  shellcheck on `PATH`).

### Dependency updates

`.github/dependabot.yml` opens weekly PRs for Gradle (root build and version
catalog, `build-logic`, `integration-tests`), npm (`economy-explorer`), GitHub
Actions (keeping the SHA pins) and the two Dockerfiles. Minor and patch updates
are grouped into one PR per ecosystem; majors come one by one. They go through
`ci-gate` like any other PR.
### Container images & deployment

`treasury-rest-api` and `economy-explorer` ship as Docker images to a **Harbor**
registry and are rolled out by **Argo CD Image Updater**. Images are tagged
`<env>-sha-<short>` per overlay, where the env prefix (`development` /
`production`) is what Argo watches:

- authorized **`[DEPLOY]` branch push** → `development-sha-…` (+ `:latest`)
- push to **`main`** → `production-sha-…` (+ `:prod`)

Registry credentials and Harbor coordinates (`HARBOR_REGISTRY`, `HARBOR_USERNAME`,
`HARBOR_PASSWORD`) and the Maven publishing login (`REPO_USER`, `REPO_PASS`) are
secrets of the GitHub Environments `production-publish` (jobs on `main`, deployment
branch policy: `main` only) and `development-publish` (`[DEPLOY]` branch publishing,
branches allowed). Every job that reads them declares its `environment:`;
`.github/scripts/workflow-environments.test.mjs` checks that.

### Dev server

The sandboxed copy of the production server on the paseo machine
(`~/democracycraft-clone`, started by its `start-local.sh`) runs the selected `[DEPLOY]` commit.
CI never connects to it: `dev-server-publish` publishes the jars and a
`manifest.json` (commit, jar names) as the `dev-latest` prerelease, and
[`ops/dev-server/agent.mjs`](../ops/dev-server/agent.mjs), run by the
`hibernia-dev-server` systemd unit on that machine, polls it every minute.
On a new commit the agent stops the server, runs `:economy-flyway:flywayMigrate`
at that commit against the sandbox database, swaps the plugin jars and starts
the server again. If the server does not reach `Done`, or one of our plugins
fails to enable, it puts the previous jars back (migrations stay applied). Each
deploy shows up as a GitHub deployment to the `democracycraft-dev` environment.
The agent also restarts the server if it crashes.

The agent validates `manifest.json` before it touches a file (a 40-hex commit, plain
`.jar` names, a version and a SHA-256 for every jar), downloads only the jars it lists,
and checks each against its SHA-256 before installing. The migration build runs with a
minimal environment (no staging secrets). Jars are copied to `plugins/.incoming/` and
renamed into place; if installing fails the build is marked failed and the previous jars
are restored and started with the same health check. `refresh-staging.py` stops if the
economy schema holds a table that is in neither its `COPIED_TABLES` nor `CLEARED_TABLES`
set, so a new table is reviewed before it is copied to staging.

- Console and agent logs: `journalctl -u hibernia-dev-server -f`
- `node ~/democracycraft-clone/dev-deploy/agent.mjs ctl status | console <cmd> | deploy | pause | resume`
- Pause before running `clone.sh`, then `ctl deploy` after resuming to put the
  selected development jars back over the production ones it downloads.
- Installing the agent: see the header of
  [`hibernia-dev-server.service`](../ops/dev-server/hibernia-dev-server.service).
  To update it, copy the new `agent.mjs` over the installed one and run
  `ctl restart`.

The development `treasury-rest-api` and `economy-explorer` in the cluster use
the same sandbox database, so the dev API, explorer and server all see the same
data. `start-local.sh` relays the database to the node's pod-network address
(reachable from pods only), which the deployment repository's development
overlays use directly (a selectorless Service would need an EndpointSlice, and
Argo CD excludes those from sync). A cluster Secret holds the dev database
login, the dev server plugin's JWT secret and the explorer's admin token.
[`setup-cluster-secret.sh`](../ops/dev-server/setup-cluster-secret.sh) creates
or refreshes that Secret; run it on the dev node when the token nears expiry (180
days) or the dev server's secrets change.

## Select a development deployment

Push a non-main branch whose **tip commit** is authored by GitHub user
`ParadauxIO` and contains the exact, case-sensitive marker `[DEPLOY]` anywhere
in its message. The push and any rerun must also be initiated by `ParadauxIO`.
The shared `deployment-policy.yml` checks the event and commit identity before
any deployment build starts. Each publishing job checks the policy again, so a
non-owner rerunning only failed jobs cannot reuse an earlier owner's approval.
A marker in an older commit does not qualify.

For example, with your Git author email linked to your GitHub account:

```bash
git commit --allow-empty -m "[DEPLOY] Test this branch in development"
git push origin HEAD
```

This selects the tip revision for all five development publishers: the rolling
`dev-latest` plugin bundle, Treasury and Business API snapshots, and both Harbor
images tagged `development-sha-<short>` and `latest`. Path filters do not apply,
so an empty marker commit deploys the complete selection. Existing tests still
gate API and image publishing. Publication is serialized per destination across
branches; separate workflows may complete at different times.

Ordinary branch pushes, tag pushes, and manual development dispatches do not
deploy. Main remains the production branch: each main push builds production
images, and manual image dispatches on main are supported. A marker on main does
not publish development artifacts. A branch must contain these workflow changes
before it supports this trigger. This is a deployment-selection policy for
repository collaborators, not protection against someone who can edit workflows.

## Release flow

- Work branches from **`main`**, the default branch. Development deployments
  use the explicit `[DEPLOY]` trigger above.
- Work lands on **`main`** through pull requests. Keep incomplete and
  migration-dependent features behind [default-off release flags](feature-flags.md).
  Explorer can deploy up to 12 hours before plugins apply migrations; an operator
  enables those features after the schema and compatible consumers are ready.
- Every push to **`main`** runs
  `plugin-release.yml`, which waits for successful full main-push CI and its `ci-gate`.
  The REST API and Explorer image builds wait for the same gate.
- CI generates `YEAR.MONTH.RUN.ATTEMPT-gCOMMIT`, for example
  `2026.10.142.1-gabc123def456`. The calendar uses UTC; RUN is the release
  workflow's incrementing run number, ATTEMPT distinguishes retries, and COMMIT
  is the first 12 characters of the main commit. Keep this workflow as the sole
  owner of production versions; independent workflows have independent counters.
- The four plugin filenames and embedded versions, plus the Maven version of
  `treasury-api`, share this value via Gradle's `-Pversion`.
  Business API 4 uses a separate semantic major: release CI supplies
  `-PbusinessApiVersion=4.0.0-<bundle-version>`. Local builds and its development
  snapshot publisher default to `4.0.0-SNAPSHOT`. API snapshots publish only on
  authorized `[DEPLOY]` pushes. See the
  [Business API migration guide](components.md#migrating-to-business-api-4-adt-106--adt-69).
- GitHub release `economy-v<VERSION>` contains the four plugins, API jars, and
  `manifest.json`: full commit SHA, version, run ID, attempt, build time, plugin
  filenames and their SHA-256 checksums. API sources/Javadoc jars are included.
  Consumers use the manifest's `jars` list to select the deployable plugins.
- Releases are uploaded as drafts and published only after all assets arrive.
  Existing assets/tags are never overwritten. A failed publish may leave a
  draft or partial Maven publication; rerun failed jobs to get a new attempt
  version. Deploy a completed release, never a draft or partial publication.
- Builds may finish out of order. They deliberately do not update GitHub's
  `latest` pointer. Select an explicit release tag/commit for deployment; do not
  infer deployment order from completion timestamps.
- Development plugin builds use `YEAR.MONTH.RUN.ATTEMPT-dev-gCOMMIT`. The existing
  `dev-latest` prerelease remains a rolling pointer for the dev deploy agent;
  the manifest's `jars` array remains compatible with that agent.
- Production deployment should download the selected release, verify its
  checksums, and install those exact jars without rebuilding. Retain old
  releases for rollback when the database schema remains compatible.
- Merging stages production plugins for configured SFTP targets. Activation and
  bundled migrations wait for the next server startup; container image workflows
  still run independently on main. See [production staging](#production-plugin-staging-on-merge)
  and use the [release runbook](release-runbook.md) for destructive schema changes.

See [conventions.md](conventions.md) for the branch model and how taskl.ie tasks move
through their workflow.

## Root-build invocation

The build is a **single root Gradle build**. Every JVM job invokes the root wrapper —
`sh ./gradlew build` in CI, or a project-scoped task such as
`sh ./gradlew :treasury-rest-api:bootJar` — rather than `cd`-ing into a project
directory. Only the `economy-explorer` npm steps set `working-directory:`, which is
correct (the explorer is a Node project outside the Gradle graph). New workflows
should follow the `:<project>:<task>` form.

## Production plugin staging on merge

`plugin-release.yml` waits for the exact commit's `ci.yml` **push to main** run
and its `ci-gate` job to succeed before publishing an immutable release. This
covers the full main CI pipeline, including JVM, mutation, explorer, migration
and live integration suites. It replaces the release workflow's duplicate JVM-only
check. PR runs, development branch runs and filtered manual CI runs cannot authorize a release.
The REST API and Explorer image workflows call the same gate on `main`, so their production images are built only for a commit whose full CI passed. Manual release runs and retries use the same gate. Failed/cancelled CI, missing or
skipped gates, API errors and a 100-minute wait timeout block publication and
staging. After fixing/rerunning CI, retry the release workflow for that commit.

Its `stage` jobs download that exact release and stage the four economy plugins via
SFTP. They do not restart the server or connect to its database. Treasury applies
its bundled `economy-flyway` migrations when the server next starts, before
creating its application pool, injector, accounts or API registrations.

### Configure targets once

Set repository variable `ECONOMY_DEPLOY_TARGETS` to a JSON list of GitHub
Environment names, for example `["democracycraft", "statecraft"]`. Leaving it
unset (or `[]`) publishes releases without contacting servers. If a target is
listed but required deployment settings are unset or empty, staging exits
successfully with a notice listing the missing setting names and makes no SFTP
connection. `SFTP_PORT` defaults to `22`. Invalid configured values, authentication
failures, checksum failures and transfer errors still fail the staging job.
Each named Environment needs:

| Setting | Kind | Value |
|---|---|---|
| `SFTP_HOST` | secret | Server DNS name or IPv4 address |
| `SFTP_USER` | secret | Deployment SFTP username |
| `SFTP_PASS` | secret | SFTP password (same credential name as the existing Infisical-backed SFTP tools) |
| `SFTP_PRIVATE_KEY` | secret | Optional unencrypted SSH private key instead of a password; authorize its public key on the server |
| `SFTP_KNOWN_HOSTS` | secret | Trusted host key, required unless host-key checking is disabled; use `[host]:port` for nonstandard ports |
| `SFTP_STRICT_HOST_KEY_CHECKING` | variable | `yes` by default; set `no` for targets with rotating Pterodactyl host keys |
| `SFTP_PORT` | variable | SFTP port, default `22` |
| `SFTP_UPDATE_DIR` | variable | Absolute path as seen by SFTP, e.g. `/plugins/update` or `/home/container/plugins/update` |

Create the parent `plugins` directory beforehand. The update path must match
Paper's `settings.update-folder` in `bukkit.yml`. The deployment account needs
read/write/rename access there, including reading uploaded files back for hashing.
Authentication supports the existing password-based SFTP setup or an SSH key.
Host-key checking defaults to strict for both. DemocracyCraft uses `no` because
its Pterodactyl host keys rotate; this disables server identity verification and
requires no `SFTP_KNOWN_HOSTS` secret. Supply deployment-scoped credentials through
the Environment secrets; no local Infisical credentials are copied by this job.

Before enabling automation, install the first complete release during a controlled
restart and configure Treasury's database/migration credentials. Remove any old
pending economy JARs from `plugins/update`: automation owns only `treasury.jar`,
`business.jar`, `chestshop.jar` and `treasury-api-plugin.jar`, and never deletes
unrelated plugins or historical version-named pending files. Keep a database
backup and the previous complete release for recovery. The first upgrade from a
Treasury version without the release check must not overlap an upload.

### Staging and activation

The job validates the release SHA, version, four-plugin manifest and local hashes.
It uploads into a hidden per-release subdirectory of `plugins/update`, reads each
file back and checks its SHA-256, then promotes the files to stable names in the
update directory. Treasury is promoted last. Repeated merges replace the pending
bundle rather than accumulating multiple versions. Abandoned hidden staging
directories can be removed after their jobs finish; Paper does not load them.

Staging jobs serialize per environment. Each checks that its commit is still the
`main` tip before uploading and again before promotion, so a slower superseded
build cannot overwrite a newer staged release. A newer merge that fails CI leaves
the previously staged release in place.

SFTP cannot atomically replace four files with respect to server startup. Treasury
therefore checks all four installed plugin versions before migration and requests
server shutdown if a plugin is missing or has a different version. Migration or
other Treasury startup failures also request shutdown. An interrupted promotion
can require restaging the complete current release before restarting. Avoid
restarting during promotion to avoid this recoverable startup failure. This is
staging for the next normal restart, not a hot reload or an automatic restart.

After restart, check the four plugin versions and Treasury's `Economy schema ready`
startup message. Workflow success means **staged**, not that the server has
activated or health-checked the release. Production SFTP and real restart checks
must be exercised when provisioning the target; unit tests cannot prove a host's
SFTP permissions, update-folder behavior or startup configuration.

### Shared schema and recovery

Treasury bundles the SQL from the existing `economy-flyway` module unchanged and
uses the existing `flyway_schema_history` table. The normal startup path never
baselines, repairs or cleans. Applied checksum mismatches and databases newer than
the bundled migrations fail startup. Supply both `database.migrations.username`
and `database.migrations.password` for a separate migration user; leaving both
empty uses the application credentials. Both connections target the same database.
The migration user needs the DDL/trigger privileges required by the checked-in SQL.

REST API and explorer deployments continue independently. Add schema before
requiring it in those services; keep migrations compatible with their running
versions and deploy destructive changes in a coordinated maintenance window.
Do not automatically roll back JARs after a migration failure: MariaDB DDL can
already have committed. Inspect schema/history, recover from a compatible backup
when needed, and deploy a corrected complete release. The administrative Flyway
Gradle tasks (`:economy-flyway:flywayInfo` and friends, see
[database.md](database.md#deploying-a-schema-change)) remain available for
deliberate recovery and rehearsal, not as a second automatic migration owner.

### Report the live plugin release to Tasklie

Treasury can report the **running** economy bundle after Paper's server-load event,
when Treasury, Business, ChestShop and TreasuryAPI are all enabled at the same
release version. Uploading jars to `plugins/update` does not send a report.
Reporting is opt-in and does not restart the server or affect economy availability.

In Tasklie's API and MCP settings, create a Paradaux workspace API key with a role
that can manage settings (`settings.manage`), then
configure Treasury's `config.yml` on the intended production server:

```yaml
tasklie:
  enabled: true
  token: "" # Prefer TASKLIE_DEPLOYMENT_TOKEN in the server environment.
  environment: democracycraft-plugins
  app: democracycraft-plugins
```

Supply the token through `TASKLIE_DEPLOYMENT_TOKEN` or `tasklie.token` and restart
normally. Keep reporting disabled in sandbox clones; never copy the production
reporting token into a clone. Development and snapshot version strings are
rejected, but a clone running production jars still needs reporting disabled.
Use a distinct environment for each server's plugin bundle. In particular, do not
reuse Explorer's environment: Tasklie currently groups live releases by project
and environment, not by application. Custom environments show a live deployment;
only the literal `production` environment drives Tasklie's production delivery
status and automatic issue completion.

The plugin calls `POST https://app.taskl.ie/api/public/w/paradaux/deployments/completions`
with the workspace key as a bearer token. Treasury supplies `source: custom`,
the 12-character commit embedded in its release version as `sha`, repository
`ParadauxIO/hibernia-economy`, the configured environment, and a `completedAt`
startup timestamp. The `eventId` combines `tasklie.app` (a stable server name,
at most 100 characters) with that timestamp. Tasklie displays the commit rather
than the full plugin version and resolves it through its GitHub integration.
Link the repository to the correct Tasklie project and configure the GitHub App
for PR and task association. This endpoint uses workspace API keys, not the
separate `tdp_…` credential used by `/api/public/hooks/argo`; existing Argo
credentials do not need to be replaced.

HTTP runs asynchronously with a 10-second request timeout, without following
redirects. Temporary connection failures, HTTP 429 and server errors retry every
60 seconds, up to ten attempts per startup. Every retry keeps the same timestamp
and payload for idempotency; a disabled/mismatched plugin stops subsequent
attempts. Only a JSON response with `status: "ok"` or `status: "duplicate"` counts as success.
Authentication/configuration failures stop retries and leave a warning; reporting
never logs credentials or response bodies. After fixing configuration, restart to
retry. Look for `Tasklie confirmed live economy release <version>` in the server
log and the matching commit on Tasklie's Deployments page. This records successful
activation, not ongoing server uptime or health.
