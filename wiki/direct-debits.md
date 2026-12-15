# Business direct debits

A customer approves a mandate from their personal account to a firm's
designated account. The firm selects its default receiving account when it
proposes the mandate. The mandate stores that account ID. Changing the firm's
default later leaves the existing agreement in place. See the
[customer and business guide](../economy-explorer/docs/guides/direct-debits.md)
for commands and examples.

## What happens after approval?

Only the named customer can accept or decline. Proposals expire after seven
days. A firm can have one pending proposal per customer. The owner or a
member with ADMIN or FINANCIAL access can propose, charge or cancel for the
firm. Customer commands use `business.pay` and firm commands use
`business.finance`.

| Kind | Collection rule |
|---|---|
| On demand | A firm requests each charge in game. The sum of reserved and collected amounts cannot exceed the approved cap for the UTC period. |
| Recurring | Approval makes the first payment due immediately. The one-minute job collects a fixed amount once per UTC day, Monday-based week or calendar month. |

A failed recurring payment can be retried hourly, up to three attempts total
in the period. Three consecutive exhausted periods suspend the mandate.
The customer can resume it. Cancellation stops new reservations. A previously
reserved payment can still settle.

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

Apply V54 and V57 and deploy matching Business, REST and Explorer builds
before enabling. Older Business builds cannot read the HELD status.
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
