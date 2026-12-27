---
title: Government API keys
order: 7.5
description: Issue a token for one department account, verify its access, replace it or revoke it.
---

# Connect an app to a government account

A government API key lets an app read private transactions, subscribe to
[webhooks](/docs/guides/webhooks) and send payments from **one department
account**. If you only need to view or pay from the account in Minecraft,
use [government account commands](/docs/guides/government-accounts).

> [!WARNING]
> Anyone with the token can act within its scope. Staff can set spending
> limits for each key. By default neither limit is set. Keep the token in the
> app's secret store and out of screenshots, tickets and public chat.

## Check spending in Explorer

Open [Developer](/me/developer) and select **Usage and limits** for a key you
issued. Check the department, last authentication, payments and remaining daily
allowance. A read can update the authentication time without moving any money.
The history starts when tracking began.

Staff can cap a single payment and the total spent each UTC day. For example,
with a $25 payment limit and $10 left today, a $12 payment fails with
`403 SPENDING_LIMIT_EXCEEDED`. Check both limits before retrying. Zero stops
payments. Daily spending resets at midnight UTC and survives token rotation.

## Issue a key

Staff must enable government keys on your server. Issuing or replacing a key
in Minecraft requires the separate `treasuryapi.government.issue` permission.
You must also be a member or authorizer of the account, directly or through a group.

1. Confirm the department's numeric Treasury account ID with the administrator.
   This example uses account `42`.
2. Run `/treasuryapi government issue 42` in Minecraft.
3. Check the account number on the receipt before using the token. Click the
   token to copy it. It's shown once. Record the **key ID** separately so you
   can manage the key later.

If the command asks you to choose an active government account, check the
account ID and whether the department account is archived.

## Verify access before sending money

Follow [Using the economy API](/docs/guides/api) to choose the server's base
URL and send the token as a bearer token. Start with a read-only request.

```http
GET /api/v1/accounts/42/transactions
Authorization: Bearer <token>
```

A successful request returns HTTP 200, even if the history is empty. A private
history request for another account should return 403, even if you personally
manage both accounts. Public balance lookups can't verify that restriction.
For payments the API always uses the account on the key. Passing another
`fromAccountId` cannot switch the source.

## Replace or revoke a token

Run `/treasuryapi government list` to find keys you issued and the keys of
department accounts where you are an authorizer. The commands below
use **key ID 17**, even though the account ID is 42.

| Situation | What to do |
|---|---|
| The token is expiring or lost | Run `/treasuryapi government reissue 17`. Replace the app's stored token immediately and repeat the history check. |
| The app rotates its own token | Call `POST /api/v1/auth/rotate` with the current token. Save the returned token before the next request. |
| The token leaked or the app is retired | Run `/treasuryapi government revoke 17`. Revocation is permanent. Issue a new key if the app still needs access. |
| The app needs a different account | Issue a key for that account. Replacing a token keeps its original scope. |

A key stays active until it is revoked, including after its issuer leaves the
department. When you remove someone from a department account, revoke the keys
they issued. The owner, a current authorizer of the account (directly or through a group) or an
admin in Explorer under **Admin → API keys** can do this.

Tokens last 180 days. Both replacement methods invalidate the previous token.
If you see `TOKEN_SUPERSEDED`, check that every instance of the app has the
replacement.

## When the key owner loses access

When staff have turned on the key owner check, a government key works only while
its owner can spend from the account. That means the owner holds the account or is
a member or authorizer of it, directly or through a group. Otherwise requests,
including `POST /api/v1/auth/rotate`, return HTTP 403 with `KEY_OWNER_NO_ACCESS`.
The key is not revoked: it works again when the owner's access returns. Ask an
authorizer of the account to restore access, or to revoke the key and issue a new one.

## When the server pauses government keys

A valid token can return HTTP 404 with `FEATURE_DISABLED`. Pause requests until
staff restore access. You can still list and revoke your keys. Webhooks created
with a government key queue deliveries during the pause and resume afterwards.
Webhooks created in Explorer continue normally.

## Department operations

All paths below start with `/api/v1/government`. Each key works only within
its department account. A department can also [request a direct debit](/docs/guides/api#request-a-direct-debit)
for voluntary payments.

### Fines

Send `POST /fines` with an `Idempotency-Key` and a body like this.

```json
{"playerUuid":"00000000-0000-0000-0000-00000000a1ce","amount":"25.00","reason":"Parking violation"}
```

The fine is collected immediately, like an in-game `/fine`: the player's
personal account is debited when the request succeeds, and a player who cannot
afford it gets an error and no fine is recorded. Retrying with the same
`Idempotency-Key` returns the original fine and never collects twice. Use
`GET /fines` to see the fines issued through the API with their payment
transaction IDs and revocations.

The fined player's in-game notice and the post in the fines Discord channel are
not sent by the request itself. The server sends them within about ten seconds
of the request, and only while the `treasury.external_announcements` flag is on.
A player who is offline when it runs gets no notice, as with `/fine`. With the
flag off, the fine is still collected and recorded.

### Payroll

Use `PUT /payroll/{playerUuid}` with `{"amount":"100.00"}` to set the amount
per payment. List the roster with `GET /payroll?offset=0` and remove an entry
with `DELETE /payroll/{playerUuid}`. Your app schedules each payment by sending
`POST /payroll/{playerUuid}/pay` with the expected amount and a unique
`Idempotency-Key`. A changed salary fails the request. Normal key spending
limits apply. Read `GET /payroll/payments` for payment history.

Lists return up to 50 records. For fines and payment history, pass
`?before=` with the last fine ID or transaction ID to read older records.

### Revenue and expenditure

`GET /report?from=2026-01-01&until=2026-02-01` returns total credits, total
debits and net flow for January. Dates are UTC, the end date is exclusive and the maximum range is
366 days.
