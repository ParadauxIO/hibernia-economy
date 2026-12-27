# Government API keys

Use a government key when an integration needs private history, webhooks or
payments for a single department account. Give the issuer the
[help centre walkthrough](../economy-explorer/docs/guides/government-api-keys.md).
For a notification-only integration, consider an Explorer webhook, which
requires no API token.

## Who can issue and use a key?

| Actor | Authority |
|---|---|
| Player with `treasuryapi.government.issue` | Issue and reissue their own keys only for active government accounts where they are a member or authorizer, directly or through a group. The permission defaults to false even for operators. Keep it off general government roles. |
| Original issuer | List and revoke their own keys with the default list and revoke permissions, even during a pause. Reissue is limited to the key's current owner. |
| Current authorizer of the account | List and revoke every government key of that account, including keys another official issued, even during a pause. Authorizer access recorded directly on the account and access held through a group both count; the group is read from LuckPerms for the player running the command. |
| Token holder | Act within the stored account scope and rotate the token through REST. Removing the issuer's permission leaves existing credentials active while `treasury.government_key_access_check` is off. Revoke a compromised key. |

TreasuryAPI stores the issuer, key type, account ID and token identifier in
`api_keys`. The token appears once in chat. REST requires a positive integer
account claim matching the stored account ID. The issuer's other memberships
cannot expand private history, feed or webhook access. For transfers, REST
uses the key's account as the source even if the request supplies a different
`fromAccountId`. Usual balance and authorization checks apply. The issuer UUID is
`api_keys.owner_uuid_bin`. It identifies who created the key. Anyone holding
the token can use it, so it cannot identify the person behind each request.

## When an official leaves a department

A key stays active until it is revoked. Removing someone from a department
account, or removing their permission, does not revoke the keys they issued.
Include revoking their keys in the removal. A key can be revoked by its owner, by a current authorizer of the
account with `/treasuryapi government revoke <keyId>` (`/treasuryapi government list`
shows the account's keys), or by an admin in **Admin → API keys**.

## Key owner access check

While `treasury.government_key_access_check` is on, REST accepts a government key
only while its owner can spend from the key's account. This is checked on every
request, including `POST /api/v1/auth/rotate`. The owner can spend when they are:

- the owner of the account, or
- a member or authorizer of the account recorded directly (`account_access`, not removed), or
- in a LuckPerms group holding a member or authorizer grant on the account
  (`account_group_access` joined to `explorer_lp_group_member`).

Otherwise REST answers `403 KEY_OWNER_NO_ACCESS` and the key stays valid, so it
works again when the owner regains access. The rule is the same one webhook
subscriptions use to stay tied to a government account.

LuckPerms is the source of truth for group access. `GroupReconciliationTask` in
TreasuryAPI copies group membership into `explorer_lp_group_member` about every 30
minutes, including offline players. REST counts a group membership only from a row
written in the last two hours, so a membership the sync stopped refreshing expires.
If no row in the table was written in the last two hours, the sync is not running and
group membership can't be judged. A key whose owner fails the check is then still
accepted when its account grants access to a group, and REST logs one WARN per key
and hour (key id only). A key on an account with no group grant is always decided from
ownership and direct rows.

The flag is registered by V73 and is off by default. Before enabling it, confirm the
sync is running:

```sql
SELECT MAX(synced_at) FROM explorer_lp_group_member;
```

The lookup adds one indexed query to each government request. With the flag off, every otherwise valid key is accepted.

## Spending and activity

Open **Admin → API keys → Usage and limits**. Issuers can see their own keys
under **My account → Developer**. Last authentication includes reads. Payment
totals include only new ledger transfers recorded since tracking began. V58
records issuance, rotation and revocation from both Paper and REST. Events
identify the key owner. Use Explorer's audit log for staff actions.

A blank ceiling is unlimited by default. Zero blocks payments. Both the
per-payment ceiling and the daily ceiling apply independently to each key,
even when several keys share an account. Rotation and edits retain the day's
spending. The daily window starts at 00:00 UTC. A breach returns
`403 SPENDING_LIMIT_EXCEEDED`.

After deduplication, REST updates the locked `government_key_policy` row
conditionally and writes `government_key_payment` with the ledger transaction
ID in the same transaction. Replays consume no extra allowance. Test with
`OversightIT` for concurrent settlement, failed writes and midnight rollover.
Limit changes require `api_keys.limits`, a linked operator and a reason.

## Verify a deployment

Keep issuance disabled until Treasury has applied migrations through V60 and the deployed TreasuryAPI, REST and Explorer
builds support [release flags](feature-flags.md). Test against a disposable
database first. From the repository root, run the live command tests and the
Spring integration tests in sequence.

```sh
bash ops/integration/run.sh -- --tests '*ReleaseFlagsTest.government*'
bash gradlew :treasury-api-plugin:test :treasury-rest-api:test --tests '*IT'
```

1. With the flag off, a permitted issuer should see an unavailable message
   and no new key. Enable `treasury.government_api_keys` in **Admin → Feature flags**.
   Allow each consumer to refresh.
2. Issue for a test department and check private history there (200) and on
   the issuer's personal account (403). Verify both balances after a small
   payment. A public balance lookup alone cannot prove isolation.
3. Reissue in chat, then rotate via REST. Each replacement keeps the same
   scope and invalidates the previous token.
4. Disable the flag. A valid government token should return
   `404 FEATURE_DISABLED`. Revoke the test key while paused and remove the
   temporary issuance permission.

## Pause and resume delivery

Disabling blocks new issuance, reissue and authenticated government requests.
It leaves keys, subscriptions and already accepted work intact. Government
subscriptions with `api_key_id IS NOT NULL` queue events without consuming
attempts. Explorer subscriptions have a null key ID and continue delivering.
Check the pending queue before resuming so receivers can handle the backlog.

```sql
SELECT s.subscription_id, COUNT(*) AS pending, MIN(d.created_at) AS oldest
FROM webhook_subscription s
JOIN webhook_delivery d ON d.subscription_id = s.subscription_id
WHERE s.key_type = 'GOVERNMENT' AND s.api_key_id IS NOT NULL
  AND s.active = 1 AND d.status = 'PENDING'
GROUP BY s.subscription_id;
```

## Department operations

Existing department keys can manage a payroll roster and issue fines
within their account. Review which integrations should keep access
before rollout. The [API guide](../economy-explorer/docs/guides/government-api-keys.md#department-operations)
covers payment history, reports and withdrawals. Payroll payments count
against existing per-key limits. Fines are collected when issued, like
in-game `/fine`; the Idempotency-Key is stored on the fine row.

The REST API cannot reach online players or Treasury's fine webhook, so an
API fine is announced by a Treasury task instead: see
[External announcements](feature-flags.md#external-announcements-adt-310). While
`treasury.external_announcements` is off, an API fine debits the player and is
recorded, but the player gets no in-game notice and the fines Discord channel gets
no post. Once it is on, both happen about a minute after the request (the task
waits 60 seconds for a transaction to settle, then runs every 10 seconds), for
online players only, as with `/fine`.

For department mandates, deploy the [Business job](direct-debits.md#verify-before-enabling)
before REST. Pausing government keys blocks API calls. Existing agreements
remain subject to the separate direct debit flag.

## Personal and business keys (ADT-296, ADT-307)

While `treasury.key_owner_relationship_check` (V77, off by default, independent of the
government flag) is on, REST also checks on every request that the key owner still holds
the relationship the key was issued for, answering `403 KEY_OWNER_NO_ACCESS` otherwise:

- **Personal key:** the owner still owns the key's account (`accounts.owner_uuid_bin`).
  Personal keys are only issued on the owner's own personal account, so member and
  authorizer rows are not read.
- **Business key:** the owner is the proprietor of the key's firm and the firm is not
  archived (`firm.proprietor_uuid_bin`, `is_archived = 0`). This is the rule
  `ApiKeyServiceImpl` applies to issue and rotate a business key; employees and roles,
  and so `business.permissions.enabled`, play no part.

One primary-key lookup per request; nothing is cached. A missing flag row reads as off,
so REST can deploy before V77 has run. The key stays valid and works again when the
owner regains the relationship.

Before turning the flag on, count the unrevoked keys it would refuse and tell their owners:

```sql
SELECT k.key_type, COUNT(*) FROM api_keys k
  LEFT JOIN firm f ON f.firm_id = k.firm_id
  LEFT JOIN accounts a ON a.account_id = k.account_id
 WHERE k.revoked = 0 AND (k.expires_at IS NULL OR k.expires_at > NOW())
   AND ((k.key_type = 'BUSINESS' AND (f.firm_id IS NULL OR f.is_archived = 1
         OR f.proprietor_uuid_bin <> k.owner_uuid_bin))
     OR (k.key_type = 'PERSONAL' AND (a.account_id IS NULL OR a.owner_uuid_bin <> k.owner_uuid_bin)))
 GROUP BY k.key_type;
```
