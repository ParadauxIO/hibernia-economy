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
recorded in the existing audit trail; audit storage failures follow the existing
fail-open audit policy.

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
| `business.direct_debits` | V54 and V57 | Deploy Business, REST and Explorer together. Review outstanding reservations and overdue agreements before resuming. |
| `treasury.government_api_keys` | V53 and V58 | Deploy TreasuryAPI, REST and Explorer. Check issuance permissions. New keys have no default spending ceiling. |

Pausing hides the new activity views and blocks oversight changes. Government
keys can still be listed and revoked. A pause preserves earlier limits and
agreements. Government webhooks tied to keys may have queued deliveries.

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
