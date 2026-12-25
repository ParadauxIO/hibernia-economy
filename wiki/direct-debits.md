# Business direct debits

A customer approves a mandate from their personal account to a firm or government department. The firm selects its default receiving account when it
proposes the mandate. The mandate stores that account ID. Changing the firm's
default later leaves the existing agreement in place. See the
[customer and business guide](../economy-explorer/docs/guides/direct-debits.md)
for commands and examples.

## What happens after approval?

Only the named customer can accept or decline. Proposals expire after seven
days. A firm can have one pending proposal per customer. The owner or a
member with effective `money.spend` access can propose, charge or cancel for the
firm. Customer commands use `business.pay` and firm commands use
`business.finance`.

| Kind | Collection rule |
|---|---|
| On demand | A firm or department requests each charge through the API or a firm command. The sum of reserved and collected amounts cannot exceed the approved cap for the UTC period. |
| Recurring | Approval makes the first payment due immediately. The one-minute job collects a fixed amount once per UTC day, Monday-based week or calendar month. |

A failed recurring payment can be retried hourly, up to three attempts total
in the period. Three consecutive exhausted periods suspend the mandate.
The customer can resume it. Cancellation stops new reservations.

### What a hold or cancellation stops

- A reservation made by an in-game command while the mandate was active is
  always completed, even if staff hold the mandate or the customer cancels it
  before the transfer or its recovery runs. It was admitted within the cap and
  the customer's agreement stood when it was made.
- An API charge is only queued when it is requested. The job re-reads the
  mandate when it picks the charge up and fails the collection, without moving
  money, unless the mandate is still active.
- Recovery of a reservation left by a crash does not re-check the mandate
  status. It does require the payee: if the firm was disbanded or no longer owns
  the receiving account, the job records a transfer that already exists under
  the collection's key and otherwise fails the collection.
- A customer cannot approve a pending mandate whose firm was disbanded or no
  longer owns the receiving account.
- A recurring retry that would fall into the next period is not scheduled; the
  period counts as missed, so repeated late-period failures reach the
  three-missed-periods suspension.
- The job skips a pass while the previous one is still running.

## Explorer oversight

Customers open `/me/direct-debits`. **My businesses** shows agreements for
firms where the viewer has current financial access. Staff search
`/admin/direct-debits` with `direct_debits.read`. Filter for failed payments or
reservations outstanding at least five minutes and inspect the transaction ID.

With `direct_debits.manage`, staff can hold an active mandate, release a hold
or cancel an open agreement. REST checks the expected status and records the
linked operator and private reason in `direct_debit_intervention` atomically.
A customer can revoke a held mandate. Only staff can release it. Release keeps
the schedule, so an overdue payment can run on the next tick. A customer can
resume a mandate suspended after missed payments.

## Verify before enabling

Apply migrations through V60 (V54 through V60 for this feature). Upgrade Business before exposing the new REST
routes. Older jobs can mistake queued API charges for stale reservations and
cannot resolve a government payee. Upgrade REST before Explorer. The player
actions need Explorer’s existing Treasury service connection.

The [API guide](../economy-explorer/docs/guides/api.md#request-a-direct-debit)
covers key scope, retries and webhook subscriptions. In the mandate table,
a null firm identifies a department. The job claims API reservations by
clearing `queued` before settlement. After a crash the normal five-minute
recovery rule applies to claimed reservations. If `queued` stays set, check
the Business job and release flag before investigating the ledger.

The join listener checks unexpired pending requests after two seconds.
A separate 20-second poll checks for recent API requests to online players.
Both use the same per-session set to avoid repeating prompts.

Use a scratch database for both suites. The live runner starts its own Paper
server and changes the flags in that database.

```sh
bash gradlew :business:test --tests '*DirectDebit*'
bash ops/integration/run.sh -- --tests '*ReleaseFlagsTest.directDebit*'
```

Check approval and rejection, concurrent charges, cap resets, insufficient
funds, suspension, cancellation and recovery. Verify payer and firm balances
as well as chat replies. Before enabling `business.direct_debits` in
**Admin → Feature flags**, confirm that recovery retains the original
transaction ID and cap usage even when a payment emptied the payer's account.

## Investigate a disputed payment

Business locks the mandate and commits a `RESERVED` collection before asking
Treasury to transfer money. Treasury records the customer as authorizer and
uses a SHA-256 key derived from the collection ID. Business then records
`COLLECTED` with the transaction ID or `FAILED` with a reason.

Use this read-only query with the mandate number from chat. Compare the
receipt with the ledger before considering another charge.

```sql
SELECT c.collection_id, c.period_start, c.status, c.amount, c.attempts,
       c.txn_id AS receipt_txn, t.txn_id AS ledger_txn, c.failure_reason
FROM direct_debit_collection c
LEFT JOIN ledger_txns t
  ON t.client_dedup_key = UNHEX(SHA2(CONCAT('business-direct-debit:', c.collection_id), 256))
WHERE c.mandate_id = 12
ORDER BY c.collection_id DESC;
```

The job replays reservations at least five minutes old with the same key.
Treasury first looks for an existing transaction. If it finds one, Business
records the original ID even when the payment emptied the account. Otherwise
Treasury applies its normal authorization and balance rules before moving money.
If a failed receipt has a ledger transaction, pause collections and reconcile
the postings before retrying. A new charge receives a new collection ID and
could debit the customer again.

Disabling the [release flag](feature-flags.md) pauses the job and all debit
commands, including customer cancellation. It leaves mandates and settled
transfers intact. On resume, stale reservations can settle and overdue
recurring mandates collect for the current period only. Review outstanding
cancellation requests before resuming.
