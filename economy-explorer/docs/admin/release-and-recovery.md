---
title: Release, backup and recovery
order: 9
description: Prepare and verify releases, schema upgrades, backups, restores, rollbacks, and isolated staging refreshes.
---

# Release, backup and recovery

Choose one release SHA and a compatible set of plugin jars, REST/Explorer images,
configurations and schema migrations. Record the current and target versions for
**every tenant**. Normal releases are staged and migrated automatically (see
[Normal release](#normal-release)); the manual full-stop procedure below is for
rehearsal and recovery. The repository's
[CI/CD page](https://github.com/ParadauxIO/hibernia-economy/blob/main/wiki/ci-cd.md)
and [database page](https://github.com/ParadauxIO/hibernia-economy/blob/main/wiki/database.md)
describe the staging and migration mechanics at your release SHA. The plugin bundle requires Java 25 and Paper 26.3. Verify installed integrations
against that runtime before choosing the maintenance window.

## Migration scope

The migrations are the `V<n>__*.sql` files in the `economy-flyway` module; list
them at your release SHA, and use `:economy-flyway:flywayInfo` to see
which are pending for each tenant. The repository's
[database page](https://github.com/ParadauxIO/hibernia-economy/blob/main/wiki/database.md)
describes the schema. V40 and V41 are withdrawn and their version numbers remain
retired.

**A target that applied V40/V41 needs a pre-V40 restore.** These migrations ran only
on staging. Stop staging writers, rebuild from a verified pre-V40 backup and apply
the remaining scripts with the matching bundle. Confirm that neither
the withdrawn history nor namespace tables, routines or triggers remain. Deleting
history rows or running Flyway `repair` does not remove their enforcement. See the
[staging rebuild procedure](https://github.com/ParadauxIO/hibernia-economy/blob/main/wiki/name-namespace.md#staging-rebuild).

V42 captured original SYSTEM identities before display labels were renamed.
Verify the plugin-to-account mappings, IDs, owners and balances before and after
migrating a tenant that has not applied it. Do not infer a missing original key from
an already-renamed label or combine wallets to resolve a conflict. The optional
preparation procedure and its DDL/rollback constraints are in
[SYSTEM wallet routing](https://github.com/ParadauxIO/hibernia-economy/blob/main/wiki/system-wallet-routing.md).

## Backup and restore prerequisites

Inventory the economy schema, Realty/legacy databases where used, LuckPerms,
worlds/WorldGuard regions and plugin files. Preserve ChestShop `users.db`, item-code
stores, configs, custom-item definitions and recovery evidence. Record app versions
and secret-store versions securely. Database-only backups cannot restore lost
physical shop items or region state.

Pause writers for a coordinated game/database snapshot. A `--single-transaction`
dump gives an InnoDB database snapshot; it does not make multiple databases and
world files atomic together. Include triggers, routines and events according to
your environment's backup policy, and check command exit status, checksum, size
and object inventory. Do not print credentials or store dumps in the repository.

Rehearse restoring to an isolated target with outbound integrations disabled.
Check schema history, tables/views/triggers/routines, the
[money invariants](https://github.com/ParadauxIO/hibernia-economy/blob/main/ops/money-invariants.sql),
and representative account/firm/shop/property records. A file existing is not a
successful restore test. Define acceptable data loss and recovery time with the
server owner before a production maintenance window.

## Normal release

A merge to `main` deploys the REST API and Explorer images and stages the plugin
bundle on the game server over SFTP, in the server's `plugins/update` folder.
Nothing restarts the server. At the next server start Paper installs the staged
jars and Treasury applies the bundled Flyway migrations before the other plugins
use the database. If a migration fails, Treasury stops the server.

1. Confirm the release run staged the bundle: workflow success means **staged**, not
   activated.
2. Migrations are written to be safe at the moment they merge: they apply to any
   existing data and change no behaviour until a default-off flag is switched on.
   Check the release notes for any flag the release adds, and leave it off until
   the migration has applied.
3. After the restart, check the four plugin versions and Treasury's
   `Economy schema ready` startup message, then run the checks below.
4. The REST API and Explorer are deployed before the plugins, so they must work
   against the previous schema. No signing-secret rotation or token reissue is part
   of a normal release.

## Full-stop procedure (recovery and rehearsal)

Use this only for recovery from a failed migration, a deliberate rehearsal, or a
release that is explicitly marked as needing a maintenance window.

1. Run `:economy-flyway:flywayInfo` and
   `flywayValidate '-Dflyway.ignoreMigrationPatterns=*:pending'` for each tenant from a
   checkout of the intended release. Reconcile checksum/version problems before proceeding. Never use
   `baseline`, `repair` or `clean` as a generic fix for a failed migration.
2. Rehearse migrations and application acceptance on an isolated snapshot. Allow
   space/time for the slowest backfills and index replacements, and measure the
   full upgrade and restore.
3. Build a local rehearsal bundle from the selected SHA (`./gradlew release -Pci=true`).
   Production publication uses **Economy · Release plugins and APIs**. Retain its
   `release/manifest.json`, plugin hashes, immutable image tags/digests and the prior
   compatible artifacts/configuration.
4. Hold automatic deployment/image updates. Stop game servers, REST and Explorer
   for every tenant affected by the shared images. Confirm no application writers
   remain, then take and verify the coordinated backups.
5. Run `:economy-flyway:flywayMigrate` for the confirmed target from a checkout
   of the release revision (or let Treasury apply the bundled migrations when it
   starts). Existing managed databases should not be baselined. Require all expected migrations successful and none pending.
6. Replace plugin jars and deploy matching images/configs. Rotate the signing
   secret and reissue tokens only if the release notes say the release changes
   them; if so, coordinate the rotation across TreasuryAPI and REST,
   [renew the Explorer SERVICE credential](/docs/admin/access-and-credentials), and
   arrange personal/business token reissue. Newly issued tokens are shown once and
   must be copied securely. Start dependencies and applications, then perform the
   checks below.

Old and new versions are not necessarily schema-compatible. After a SYSTEM label
rename, old code would route using the label; a JAR-only rollback is insufficient,
and an older jar refuses a schema newer than itself.

## Acceptance before reopening

Check startup logs and migration state; run money invariants and compare expected
record counts. On staging, exercise login/linking, own/shared/denied histories,
transfer balances and ledger postings, firm staff/account access, shop buy/sell
with tax and metadata, and property operations. Check `/tax status`, published
rates, LP reconciliation and controlled webhook delivery. In production perform
authorized smoke checks and inspect existing financial state; do not trigger tax
or a broad payroll merely to test readiness.

Resume jobs/replicas/GitOps only after compatible services pass. Record the final
versions, verification evidence, backup location and any follow-up concerns.

## Failed migration or rollback

Keep writers stopped. Save the failed migration name, logs, schema history and
current snapshot for investigation. MariaDB DDL can partially commit: rerunning
or marking a migration repaired can conceal an incomplete schema.

Use either a reviewed forward repair or restore the verified pre-change backup
with the matching old binaries, configuration and world/plugin state. A code-only
rollback is insufficient after destructive schema changes. Verify invariants and
application journeys on the restored state before reopening. If writes resumed
after the backup, inventory those transactions first and agree how to preserve or
reconcile them; do not silently overwrite new financial activity.

## DemocracyCraft staging refresh

Follow the guarded
[staging-refresh procedure](https://github.com/ParadauxIO/hibernia-economy/blob/main/ops/dev-server/staging-refresh.md)
for `ops/dev-server/refresh-staging.py`. It copies **four** databases: economy,
ChestShop, Realty and LuckPerms. Older three-database manifests are invalid.

1. Create a private snapshot with the supplied export tool; retain its manifest and
   checksums. Separate database dumps are not a cross-database atomic snapshot.
2. Record replica counts and explicit cluster context; pause the deployment agent,
   GitOps/autoscaling and API/Explorer writers. Start the clone's guarded DB-only
   mode at localhost:33306.
3. Restore using the provided command. It validates the target, saves a rollback
   snapshot, sanitizes outbound hooks/link identities/API keys, migrates using the
   deployed plugin commit and runs invariants. It preserves the existing valid
   staging SERVICE identity; rotate an expired token in its authoritative store first.
4. Require `restore-result.json` and successful checks. On **success and failure**
   writers remain paused. Shut down DB-only mode, resume the agent and restore
   recorded replica/GitOps settings only after verification.
5. Check transfer, firm, shop, property and LP groups; verify no production webhook
   destinations remain. The copy still contains player/history data and must stay
   restricted; sanitization is not general anonymization.

Use the tool's documented `restore --rollback` path while writers stay paused if
recovery is needed. Restore matching worlds/configuration separately. Do not
point these commands at production.
