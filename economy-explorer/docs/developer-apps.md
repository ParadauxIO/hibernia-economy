---
title: Developer apps guide
description: Register an app, let customers connect their accounts, call the API, receive webhooks, and control the apps connected to your own accounts.
---

# Developer apps

A developer app gets limited access to a customer's account without an API key.
The customer sees what the app asks for, chooses one account and can end the
access at any time.

- [Build an app](#build-an-app)
- [Connect an app to your account](#connect-an-app-to-your-account)

## Build an app

You need a [linked Explorer account](/docs/guides/using-the-explorer). To register
an app for a firm, you must be its proprietor.

### 1. Register and submit

Open [Your apps](/me/developer/apps) and choose **Register an app**. Ask only for the
permissions the app needs:

| Permission | Allows |
|---|---|
| `balance.read` | Read the balance of the connected account |
| `transactions.read` | Read its settled transactions |
| `payments.create` | Pay from it, within limits the customer sets |

Submit the app for review. Until staff approve it, only you can connect it, and
only to accounts you control. Use that to test. A later version also needs
approval, and the approved one stays in force until then.

### 2. Create a credential

On the app's page, create a credential under **Credentials**. It is shown once. Keep it on your
server, never in a client, a browser or a public repository. An app can have two
at a time, so you can add a new one before you revoke the old one.

If the app makes payments, add the public address of each server under
**Server addresses**. Payments from any other address are refused.

### 3. Send the customer a link

The app's page has a reusable link. To know which of your customers connected,
make a single-use link instead:

```bash
curl -X POST "$BASE/api/v1/app/links" \
  -H "Authorization: Bearer $APP_CREDENTIAL" \
  -H "Content-Type: application/json" \
  -d '{"customerRef": "order-1042"}'
```

`$BASE` is the [base URL for your server](/docs/guides/api). The response has a
`path`: add it to this site's address and send the customer there. The link lasts
one day unless you set `expiresInMinutes`, up to 10080 (7 days).

If your app has a return URL, the customer comes back to it with
`status=approved`, `pending` or `declined` and, when a grant was made, `grant_id`.

> [!WARNING]
> Anyone can open your return URL with made-up values. Read the grant from the API
> and check its `customerRef` before you act on it.

### 4. Call the API

Send the grant's id in `X-Grant-Id` on every request about a customer's account:

```bash
curl "$BASE/api/v1/app/account" \
  -H "Authorization: Bearer $APP_CREDENTIAL" \
  -H "X-Grant-Id: $GRANT_ID"
```

| Request | Use |
|---|---|
| `GET /api/v1/app` | Your app, its status and permissions |
| `GET /api/v1/app/grants` | All your grants. Pass `nextCursor` as `after` for the next page |
| `GET /api/v1/app/grants/{grantId}` | One grant |
| `GET /api/v1/app/account` | The account's id and name, and its balance with `balance.read` |
| `GET /api/v1/app/transactions` | Settled transactions |
| `POST /api/v1/app/payments` | Pay from the account |

A payment needs an `Idempotency-Key`. Use a new key for each payment, and the same key
when you retry one, so that it is made only once:

```bash
curl -X POST "$BASE/api/v1/app/payments" \
  -H "Authorization: Bearer $APP_CREDENTIAL" \
  -H "X-Grant-Id: $GRANT_ID" \
  -H "Idempotency-Key: order-1042" \
  -H "Content-Type: application/json" \
  -d '{"toAccountId": 42, "amount": "12.50", "memo": "Order 1042"}'
```

| Error code | Meaning |
|---|---|
| `GRANT_NOT_FOUND` | Your app has no grant with this id |
| `GRANT_NOT_ACTIVE` | The grant is waiting for confirmation, or has ended |
| `PERMISSION_NOT_GRANTED` | The customer did not grant this permission |
| `SPENDING_LIMIT_EXCEEDED` | The payment is over a limit the customer set |
| `ADDRESS_NOT_DECLARED` | The payment came from an address you have not added |
| `APP_SUSPENDED` | Staff suspended the app |
| `APP_PAUSED` | You no longer meet the requirements, such as a linked account |

### 5. Receive webhooks

Add an `https` address under **Webhook** to hear when a customer connects, changes
or ends their access:

```json
{
  "id": "5f0c…",
  "type": "grant.approved",
  "createdAt": "2027-01-04T12:00:00Z",
  "appId": "7b1e…",
  "grant": {
    "id": "c93a…",
    "status": "ACTIVE",
    "playerName": "Steve",
    "accountId": 42,
    "permissions": ["balance.read"],
    "customerRef": "order-1042"
  }
}
```

The grant also has the player's UUID, the account name, both limits and the expiry.

| Event | Sent when |
|---|---|
| `grant.approved` | Access is active |
| `grant.pending` | The customer approved, and must still confirm in game |
| `grant.declined` | The customer declined |
| `grant.changed` | The customer lowered a limit |
| `grant.revoked`, `grant.expired` | Access ended |

You also receive events for reviews, suspension and server addresses. **Send test**
sends `webhook.test`.

[Verify the signature](/docs/guides/webhooks#verifying-a-delivery) of every delivery
with the secret shown when you added the webhook. A delivery can arrive twice, so ignore an `id` you
have already handled. A Discord webhook address gets a readable message instead.

## Connect an app to your account

Open the link the developer gave you. Check the app's name and owner, what it can
do and which account you are choosing. You can connect your personal account, or an
account of a firm you own.

> [!CAUTION]
> Never give anyone an API key, even if their app asks for one. An app should only
> need a link.

If the app can make payments, you set a limit for each payment and for each day (UTC).
You then have 24 hours to confirm in Minecraft:

```text
/treasuryapi apps
/treasuryapi apps confirm <id>
```

`/treasuryapi apps` lists what is waiting, with its limits. Use
`/treasuryapi apps decline <id>` to refuse. The app has no access until you confirm.

[Connected apps](/me/apps) shows each app's access and recent payments. There you
can lower a limit or end the access, which takes effect at once. To raise a
limit, connect the app again.
