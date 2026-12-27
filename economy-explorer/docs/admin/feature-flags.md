---
title: Release feature flags
order: 22
description: Enable or disable release features across this economy.
---

# Release feature flags

Open **Admin → Feature flags** to manage features that developers have registered
for controlled release. Each value applies to every game server, API and Explorer
using this economy's database. A flag starts disabled; deploying a release does
not enable it automatically.

You need `feature_flags.read` to view the list and `feature_flags.update` to change
values. These grants are separate from permission to use the enabled feature.

Explorer can deploy up to 12 hours before the plugins apply database migrations.
Keep migration-dependent flags disabled during this gap, so existing behavior
continues. A successful Explorer deployment does not mean the database is ready.
The flag list itself requires the initial V52 migration.

1. Read the flag's description. Confirm that the plugin deployment has completed,
   Treasury has successfully applied the required migrations, and any required
   backfill and compatible consumer deployments are complete. Migration success
   leaves the flag disabled until an operator explicitly enables it.
2. Select **Enable** or **Disable**.
3. Check the saved state and last-change details. Allow five seconds plus query
   time for active services to observe the change.
4. Check the feature's actual behavior. The page shows the stored value, not
   an acknowledgement from each running server.

If another operator changed the flag while your page was open, the save is
rejected. Refresh and review the current value before trying again. Changes are
recorded in the existing audit trail. The flag and its audit row are saved in one transaction, so if the audit row
cannot be written the save is rolled back and reports that the change was not made.

Disabling stops new operations after propagation. Transactions already underway
finish normally, and past changes are not rolled back. Services without a fresh
flag snapshot disable features after 30 seconds; they resume the saved state when
the database connection recovers. Enabling does not replay skipped scheduled jobs.

An empty list means this database has no registered release flags. Developers add
new definitions through migrations. For command-line and SQL procedures, see the
repository's `wiki/feature-flags.md` runbook.

## Payment features

Keep both flags off until the corresponding migrations and compatible builds
are live on every server. Check [payment oversight](/docs/admin/access-and-credentials)
before enabling either feature.

| Flag | Required migrations | Before enabling |
|---|---|---|
| `business.direct_debits` | V54 through V60 | Deploy Business, REST and Explorer together. Review outstanding reservations and overdue agreements before resuming. |
| `treasury.external_announcements` | V74 | Deploy the plugins first. Starts at the newest transaction, so nothing earlier is announced. Players who receive an API transfer or fine get an in-game notice, and API fines are posted to the fines Discord channel. |
| `treasury.government_api_keys` | V53 through V60 | Deploy TreasuryAPI, REST and Explorer. Check issuance permissions. New keys have no default spending ceiling. |
| `treasury.government_key_access_check` | V73 | Needs `treasury.government_api_keys`. Confirm the LuckPerms group sync is running (`MAX(synced_at)` in `explorer_lp_group_member` is recent). A government key then works only while its owner can spend from the key's account; otherwise REST returns `403 KEY_OWNER_NO_ACCESS`, including on rotation. |
| `treasury.key_owner_relationship_check` | V77 | A personal key then works only while its owner still owns the key's account, and a business key only while its owner is the proprietor of its active firm; otherwise REST returns `403 KEY_OWNER_NO_ACCESS`. |

Pausing hides the new activity views and blocks oversight changes. Government
keys can still be listed and revoked. A pause preserves earlier limits and
agreements. Government webhooks tied to keys may have queued deliveries.

## Firm permissions

These three flags move a firm's access from the legacy role bundles to granular
permissions. Do not switch them one at a time without the rollout page: follow the
repository's [firm access rollout](https://github.com/ParadauxIO/hibernia-economy/blob/main/wiki/firm-access-rollout.md),
which gives the order, the checks between steps and the rollback boundary.

| Flag | Required migration | What it does |
|---|---|---|
| `business.permissions.shadow` | V61 | Compares legacy grants and account tiers with the granular policy about once a minute and logs the difference. Changes no access. |
| `business.permissions.enabled` | V61 | Enforces granular firm permissions for in-game commands, REST, webhooks and Explorer. Role changes pause and Explorer Access opens read-only until `business.role_edits` is on. |
| `business.role_edits` | V62 | Allows firm role changes after every consumer is upgraded. Switch it off to pause edits. |

Enforcement is decided by the database from the live `business.permissions.enabled`
value, so it takes effect at once. Servers may show the old wording of a message for
about five seconds after the change.

## Treasury Wrapped

`treasury.wrapped` switches on `/treasury wrapped`, the year-end recap, and the
login reminder that points players to it.

| Flag | Required migration | Before enabling |
|---|---|---|
| `treasury.wrapped` | V68 | Seed the edition with the operator script in `ops/wrapped`. Keep the flag off while an edition is being seeded. |

While the flag is off, the command replies that Wrapped isn't available, no
reminder is sent and the recap table is left alone. Turning the flag on shows
whatever the newest edition in the table holds, so check a few seeded players
first.

## Business Wrapped

`business.wrapped` switches on `/firm wrapped`, the year-end recap for each firm,
and the login reminder that points a firm's employees to it.

| Flag | Required migration | Before enabling |
|---|---|---|
| `business.wrapped` | V78 | Seed the edition with the operator script in `ops/wrapped`. Keep the flag off while an edition is being seeded. |

While the flag is off, the command replies that Wrapped isn't available, no
reminder is sent and the recap tables are left alone.

## Name features

Both flags arrive with migration V69 and start off. With both off, names behave
as they did before V69.

| Flag | What it does | Before enabling |
|---|---|---|
| `economy.name_claims` | Records which player, firm or government account holds each name as names are written, and logs every write that one shared set of names would refuse. Refuses nothing. | Confirm that Treasury applied V69. You can turn it off again at any time. |
| `economy.name_namespace` | Also refuses a firm or government account that takes a name already held by a player, firm or government account. Does nothing unless `economy.name_claims` is on. | Turn it on a few minutes after `economy.name_claims`, once the game server runs plugins that handle refused names. Don't wait for the existing clashes to be fixed: they are never refused, and fixing them first only lets new ones appear in the meantime. Fix them on the Names page afterwards. From then on, a firm whose name a player takes is renamed to `<name>-Firm` within about a minute, and a Minecraft account that staff linked to the government account of the same name stops taking that name when it joins. |

The database reads these two flags itself, so a change applies to the next
write instead of after five seconds. Neither flag changes firms and accounts
that already share a name. The rules and the checks to run while recording are
in the repository's `wiki/name-namespace.md`.
