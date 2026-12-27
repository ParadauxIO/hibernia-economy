# Release feature flags

Release flags let you deploy incomplete features while keeping their behavior
inactive. Each flag has one value per economy database, shared by Paper plugins,
the REST API and Economy Explorer. Separate environment databases have independent
values. Flags do not grant permissions or replace ownership checks.

## Register a feature

Add a new Flyway migration in `economy-flyway`, after V52, with a unique lowercase
namespaced key (maximum 128 characters):

```sql
INSERT INTO feature_flags (name, description)
VALUES ('business.preview', 'Describe exactly what enabling this feature changes')
ON DUPLICATE KEY UPDATE name = VALUES(name);
```

The default is disabled. Registration must never overwrite an operator's choice.
Do not add an application-startup seed or reuse a retired key for another feature.
V52 intentionally registers no features and changes no existing economy behavior.

## Migration-dependent features and deployment order

Every feature that requires a database migration must use a release flag to
preserve current behavior while disabled. Economy Explorer can deploy up to
12 hours before the plugins; this is intentional. Treasury applies the
migrations when the plugins start. Explorer must continue working against the
previous schema throughout that gap.

Guard before executing queries against new tables or columns, constructing
schema-dependent services, or starting feature jobs. Hiding a UI control alone
is insufficient: guard its server actions, routes and service entry points too.
For replacements, the disabled branch must execute the existing behavior rather
than returning an unavailable error. For entirely new operations, returning
unavailable is appropriate. For example:

```ts
if (await isFeatureEnabled('explorer.preview')) {
  return loadUsingNewSchema();
}
return loadUsingExistingSchema();
```

Use this rollout sequence for each economy database:

1. Register the feature disabled in a new migration alongside backward-compatible
   schema changes. Do not enable it in that migration or on application startup.
2. Deploy Explorer with the guarded feature. A missing flag row means disabled;
   Explorer keeps using the existing schema and behavior.
3. Deploy the plugins on their normal schedule and verify that Treasury applied
   the required migrations successfully. Check that all consumers that will use
   the enabled feature are compatible, including any required backfill.
4. An operator explicitly enables the flag in Explorer's backoffice or with the
   operator script when the database and deployed consumers are ready. Applying
   the migration alone must not activate the feature.
5. Verify behavior after propagation. Disable the flag to restore the documented
   fallback if needed; disabling does not undo migrations or committed data.

Test the disabled path against the previous schema, the migrated-but-disabled
state, and the enabled state. Assert that the old-schema path performs no queries
against the new schema. Keep old columns/tables until old consumers and the
fallback no longer need them. A flag does not make destructive schema changes safe.

For the initial V52 rollout, missing `feature_flags` tables make runtime release
checks return false. Flag administration and the operator script require V52;
use them after Treasury has applied it. Runtime database users need SELECT on
`feature_flags`; Explorer and operator-script users also need UPDATE. Existing
Explorer audit and authorization table privileges still apply. Flags do not
bypass existing schema/release startup checks in other consumers.

## Check a flag in Paper

Depend on the published `treasury-api` and obtain `FeatureFlagApi` from Bukkit's
ServicesManager. Treasury owns the provider and background refresh. Business,
ChestShop and downstream plugins must not query the flag table themselves, with
one exception: the firm-permission flags, which database enforcement reads live (see
[Firm permissions](#firm-permissions-par-575)).

```java
FeatureFlagApi flags = Bukkit.getServicesManager().load(FeatureFlagApi.class);
if (flags == null || !flags.isEnabled("business.preview")) {
    // A command can send an unavailable message; listeners/jobs should return.
    return;
}
// Resolve/create the optional service only after the check.
previewServiceProvider.get().execute();
```

Checks are synchronous in-memory reads and safe on the server thread. Check again
at the public service entry point so a direct caller cannot bypass the command
wrapper. In Treasury, resolve through ServicesManager as above; do not assume Guice
constructs an API provider. Missing providers default off (`FeatureFlagApi.DISABLED`
is available as a fallback). The provider returns false after Treasury shuts down.

Keep constructors, static initializers and dependency injection providers free of
feature side effects. Register lightweight command/event/job wrappers that check
the flag before resolving optional code. Do not register a mechanic only at startup
if you expect its flag to work without a restart. Scheduled wrappers check before
each independent job; enabling must not replay missed jobs automatically.

## Check a flag in Explorer

Use the server-only helper at each service/action/route boundary:

```ts
import { requireFeatureEnabled, isFeatureEnabled } from '@/lib/featureFlags';

export async function performPreview() {
  await requireFeatureEnabled('business.preview');
  // Check the caller's existing permissions and ownership here as well.
  // Only then initialize or execute the optional feature.
}

// In a Server Component:
const showPreview = await isFeatureEnabled('business.preview');
// Pass the evaluated boolean to client components for visibility.
```

`requireFeatureEnabled` throws `FeatureDisabledError` with status 404 and code
`FEATURE_DISABLED`. Route handlers should map it through their existing error
response handling; pages can render their unavailable state. A browser-supplied
boolean is never authoritative. The helper forces request-time rendering. Check
outside shared result caches; never cache the entire guarded operation or a true
flag decision independently of this helper.

## Check a flag in Spring

Inject `FeatureFlagService` into the business service. Use
`flags.isEnabled("business.preview")` for conditional behavior, or
`flags.requireEnabled("business.preview")` before performing the operation. The
latter produces the existing API error envelope with HTTP 404 and code
`FEATURE_DISABLED`. Keep authentication and authorization checks in place.

## Enable or disable

In Explorer, open **Admin → Feature flags**. `feature_flags.read` permits reading
saved values; `feature_flags.update` permits changes. V52 grants both to the admin
role explicitly. Custom roles can receive these permissions through the existing
role editor. Concurrent stale saves are rejected; refresh before trying again.
The page shows saved database values, not a claim that every consumer has already
refreshed. Changes record before/after values in the existing audit trail, whose
sink remains fail-open if audit insertion fails.

For scripts, run from `economy-explorer` after `npm ci`, with `DB_HOST`, `DB_PORT`,
`DB_NAME`, `DB_USERNAME`, and `DB_PASSWORD` in the environment. For a local env file,
Node supports `node --env-file=.env scripts/feature-flags.mjs ...`.

```sh
node scripts/feature-flags.mjs list
node scripts/feature-flags.mjs set business.preview on PAR-556
node scripts/feature-flags.mjs set business.preview off rollback-PAR-556
```

The script prints its target database, validates inputs, rejects unknown keys,
serializes updates, increments revisions and records attribution. Repeating an
explicit set is safe (and advances the revision). It does not create an Explorer
session or audit entry; `updated_by` attributes the latest SQL/script change.

For releases that deliberately choose automatic activation, an explicit activation
migration can use the SQL below. Migration-dependent features following the
manual rollout above must instead use an operator action after readiness checks.
An operator can also execute this SQL as a script:

```sql
START TRANSACTION;
UPDATE feature_flags
SET enabled = 1, revision = revision + 1,
    updated_at = CURRENT_TIMESTAMP(3), updated_by = 'migration:Vnext'
WHERE name = 'business.preview';
-- Verify ROW_COUNT() = 1; unknown keys must not be silently created.
COMMIT;
```

Use `enabled = 0` for deactivation. Activation migrations affect every database
that receives them; use the operator script for environment-specific rollout.
Direct SQL must follow the revision/attribution contract to protect UI editors.
Readers detect even raw changes through polling, without a message bus. Direct DBA
writes bypass application authorization and cannot guarantee application auditing.

## Propagation and failure behavior

- Paper and Spring refresh serially in the background every five seconds after
  completion of the previous attempt. JDBC queries have a three-second timeout;
  pool acquisition uses the application's existing bounded pool timeout.
- Explorer refreshes on demand, at most once every five seconds per process.
  Concurrent requests share the pending load; each waits at most three seconds.
  SQL execution has a three-second server-side timeout. Idle instances refresh on
  their next check rather than running a permanent web-process timer.
- Missing keys, invalid keys/values and initial failures are disabled. A failed
  refresh retains the last successful snapshot only until its 30-second expiry.
  Snapshot age is measured from the start of the read using a monotonic clock, so
  slow queries cannot extend old enabled values. Evaluations enforce expiry even
  if the refresh worker stalls. Reads never publish a partial snapshot.
- Healthy consumers see changes within five seconds plus query time. Updates are
  not instantaneous or atomic across processes. Expiry disables new work during
  a prolonged database failure; recovery enables it again if the stored value is on.
- Evaluate once when admitting each logical operation. Already-admitted
  transactions finish normally. Disabling is not transaction cancellation or data
  rollback. Refresh failures/recovery are logged once per transition.

Flags cannot prevent compilation/linkage errors, unsafe migrations, eager feature
initialization or effects that occurred before a guard. Keep schema changes
backward compatible. For replacement mechanics, the disabled branch retains the
old behavior. Irreversible features need an explicit disable/recovery policy.

## Retire a flag

After the feature is complete, deploy code that no longer references its flag to
all supported consumers. Then remove the row in a new migration. Deleting a row
while older consumers still check it disables the feature for those consumers.
Keep keys unique forever. Per-player targeting, percentages, per-server overrides,
and Realty-specific upstream adoption are outside this initial implementation.

## Government API keys (PAR-521)

V53 registers `treasury.government_api_keys` disabled without overwriting existing
operator choices. Apply migrations through V60 and deploy compatible TreasuryAPI, REST and Explorer builds before enabling
it through the backoffice or `node scripts/feature-flags.mjs set
treasury.government_api_keys on PAR-521`. The separate
`treasuryapi.government.issue` permission remains required and default-denied.

While disabled, command/service issuance and in-game reissue are blocked. Valid
government JWTs receive `404 FEATURE_DISABLED` at authentication, including for
rotation; the rotation service also checks the flag. Other key types are unchanged.
Listing, revocation, and admin credential invalidation remain available for cleanup.
Government webhooks created with API keys pause and resume on re-enable. They do not
consume delivery attempts or prevent other subscriptions from progressing. Ingestion
continues queuing events while paused. Explorer-created webhooks keep delivering.
Disabling the flag leaves existing keys valid when the feature returns.
See [Government API keys](government-api-keys.md) for verification and queue checks.

V73 registers `treasury.government_key_access_check` disabled (ADT-269). While it is
on, REST accepts a government key only while its owner can spend from the key's
account, answering `403 KEY_OWNER_NO_ACCESS` otherwise, including on rotation.
Group access is trusted only while `explorer_lp_group_member` has a row written in
the last two hours. See [Key owner access check](government-api-keys.md#key-owner-access-check).

V77 registers `treasury.key_owner_relationship_check` disabled (ADT-296, ADT-307). While
it is on, REST accepts a personal key only while its owner holds the key's account and a
business key only while its owner is the active proprietor of its firm, answering
`403 KEY_OWNER_NO_ACCESS` otherwise. A missing row reads as off. See
[Personal and business keys](government-api-keys.md#personal-and-business-keys-adt-296-adt-307).

## External announcements (ADT-310)

V74 registers `treasury.external_announcements` disabled and creates the
single-row `external_announcement_cursor` table, which stays empty until the flag is
on. The REST API is a separate process and cannot message players or post to
Discord, so an async task inside Treasury (`ExternalAnnouncementTask`, every
`external-announcements.interval-seconds`, default 10) announces what it wrote.

- **Which transactions.** Those whose `ledger_txns.plugin_system` is `rest-api`,
  the only ledger writer outside the plugins (Explorer writes none). Every in-game
  writer (`Treasury-Pay`, `Treasury-Core`, `Eco`, `business-direct-debit`,
  ChestShop and the rest) notifies for itself and is never announced by the task.
  Adding an external writer means adding its `plugin_system` to
  `ExternalAnnouncementService`.
- **What is sent.** A fine (a `government_fines` row with `api_key_id` set) posts to
  the fines webhook and notices the fined player, as `/fine` does. A transfer into a
  personal account notices the owner, as `/pay` does, labelled "via the API".
  Offline players get nothing; there is no mailbox.
- **First enable.** With no cursor row, the first run creates it at the newest
  `txn_id` and announces nothing. After the flag has been off for a while, a
  transaction is announced only if it is less than an hour old; older ones are
  skipped and the cursor moves past them.
- **No double announcements.** A run reads up to 50 transactions after the cursor
  and moves the cursor with `UPDATE ... WHERE last_txn_id = <old>` before it sends
  anything, so a run that overlaps another run never announces a transaction
  twice (each server has its own database, so this only guards against the task
  overlapping itself). A failed announcement is logged and not retried.
- **Delay.** The cursor trails the newest transactions by
  `external-announcements.settle-seconds` (default 60), which must stay above
  `innodb_lock_wait_timeout`. A REST transaction stamps its time when it starts and
  can wait on locks before it commits, and the cursor must not pass one that is
  still invisible. An announcement therefore arrives about a minute after the
  request (the settle window plus the 10 second interval). The one hour age limit
  is raised automatically if the settle window is set close to it.

## Business direct debits (PAR-557)

V54 creates `direct_debit_mandate` and `direct_debit_collection` and registers
`business.direct_debits` disabled. Apply migrations through V60 and deploy compatible Business, REST and Explorer builds
before enabling it through the backoffice or `node scripts/feature-flags.mjs set
business.direct_debits on PAR-557`. Explorer gates agreement views and staff actions on the same flag.

While disabled, every `/business debit` command replies `business.debit.disabled`,
every service entry point rejects, and the one-minute collection job does nothing.
Disabling pauses collections without ending mandates. After re-enabling, an overdue
recurring mandate is collected once, for the current period only; missed periods
aren't backfilled. Reservations left unsettled while disabled are settled on the
first eligible job run afterwards. See [Business direct debits](direct-debits.md)
for collection rules and ledger reconciliation.

## Firm permissions (PAR-575)

V61 registers `business.permissions.shadow` and `business.permissions.enabled`, and
V62 registers `business.role_edits`, all disabled. They are rolled out in order,
with checks between steps, by [firm-access-rollout.md](firm-access-rollout.md).

- `business.permissions.shadow`: Business compares the legacy grants and account
  tiers with the granular policy on each recovery pass and logs the difference.
  It changes no access.
- `business.permissions.enabled`: switches enforcement to granular firm
  permissions. Role changes pause and Explorer Access opens read-only.
- `business.role_edits`: allows role changes once every consumer is upgraded.

**Enforcement reads the live row, not the cache.** The `firm_permission_mode` view
and the V61/V62 triggers decide from the current `feature_flags` row (with
`LOCK IN SHARE MODE` in the triggers), and the REST mappers
(`AdminFirmOperationsMapper`, `ApiKeyMapper`, `FirmMapper`,
`WebhookDeliveryMapper`, `WebhookSubscriptionMapper`), Business's
`FirmRoleMapper` and Explorer's `lib/sql/firmRollout.ts` read the row directly.
This is the one exception to the rule that consumers use the cached flag API. The
cached `FeatureFlagApi` / `FeatureFlagService` value (refreshed about every five
seconds) is for messages only: after a flip, a command can show legacy wording for
a few seconds while the database already enforces the new rules. Where Business
gates behaviour rather than text on the flag, call `FirmRoleMapper.granularEnabled()`.

## Treasury Wrapped (PAR-654)

V68 creates `treasury_wrapped` and registers `treasury.wrapped` disabled. The
operator script in `ops/wrapped` writes one row per player and edition, with the
recap already worded and formatted. Treasury only reads it.

Before enabling, seed the edition with `ops/wrapped`. The command shows the newest
edition in the table (`MAX(edition)`), so a half-seeded edition is already live for
the players who have a row, and players with no row in it get the "no Wrapped"
reply. Keep the flag off while an edition is being seeded. Enable it with
`node scripts/feature-flags.mjs set treasury.wrapped on PAR-654` from
`economy-explorer`, or in Explorer Admin → Feature flags.

While disabled, `/treasury wrapped` replies `treasury.wrapped.disabled`, the login
reminder sends nothing, the service returns nothing without querying, and the table
is not read or written. Disabling again does not clear anything: `opened_at` stays,
so players who opened their recap are not reminded after a later re-enable. A row
whose recap this version of Treasury cannot read (a newer `v`, or a value outside
the format's bounds) is treated as absent. It is logged once for each player
while the server is up, with the player UUID and edition and never the stored
text.

The `treasury.wrapped.none` reply states the rule the script applies by default:
played in the last 90 days of the season, and money moved on the personal account.
If an edition is built with another `--eligible-days`, change the message to match.

## Business Wrapped (PAR-657)

V78 creates `business_wrapped` and `business_wrapped_opened` and registers
`business.wrapped` disabled. The operator script in `ops/wrapped` writes one row
per firm and edition, with the recap already worded and formatted. The Business
plugin only reads it, and records in `business_wrapped_opened` which current
employees have opened it.

Seed the edition before enabling, and keep the flag off while it is being seeded,
for the same reasons as `treasury.wrapped`. Enable it with
`node scripts/feature-flags.mjs set business.wrapped on PAR-657` from
`economy-explorer`, or in Explorer Admin → Feature flags.

While disabled, `/firm wrapped` replies that Wrapped isn't available, the login
reminder sends nothing and neither table is read or written. Disabling again
clears nothing, so employees who opened a recap are not reminded after a later
re-enable.

Who can read a recap, and what they see:

- **Readers.** A firm's proprietor and its current employees (`firm_employee.is_current = 1`),
  for firms that are not archived. The proprietor does not need an employee row. Every read
  joins on that membership, so a player outside the firm gets the same reply as for a firm
  with no recap and the command never says which it was.
- **Edition.** The newest `edition` in `business_wrapped`, as Treasury does. A firm with a
  row only for an older edition has no recap.
- **`/firm wrapped [firm]`.** With a firm (name or ID) it opens that firm's recap. Without
  one it opens the recap if the player is in exactly one firm that has one, and lists the
  firms (each clickable, by ID, since names can contain spaces) if there are several.
- **Opened.** Opening inserts one `business_wrapped_opened` row for (firm, edition, player)
  with `INSERT IGNORE`, so it is per reader: a colleague opening the recap does not stop
  anyone else's reminder, and reseeding the edition does not start the reminders again.
- **Reminder.** Three seconds after login, one asynchronous check: firms where the player
  is a current member, the recap is in the newest edition, they have no opened row and
  `built_at` is within 14 days. One firm gets a message pointing at
  `/firm wrapped <firmId>`; several firms get one message pointing at `/firm wrapped`.
- **Unusable recaps.** A stored recap this version cannot parse is treated as absent and
  logged once per firm while the server is up, without the stored text. The parser and
  dialog are copies of Treasury's (the recap format v1 in `ops/wrapped/lib/recap.mjs`),
  because `common` has no JSON library and Business must not depend on the Treasury
  plugin; `WrappedRecapContractTest` checks both copies against the same samples.
