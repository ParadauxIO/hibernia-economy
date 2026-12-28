# Developer apps

A developer registers an app in Explorer and staff approve it. Customers then use a
link to grant it limited access to one account. Work is tracked in PAR-659. Tables
are defined in V79.

## Who can use it

Two flags are registered off by V79.

| Flag | Effect when enabled |
|---|---|
| `treasury.api_activity_log` | The REST API writes `api_activity` and `api_address_usage`. |
| `treasury.developer_apps` | Every player can use developer apps and manage API keys in Explorer. |

While `treasury.developer_apps` is off, only players with the `apps.preview`
permission can use the feature. The admin role holds it. V79 seeds the permission
with the tables, so **evaluate the gate before any query on a V79 table or on
`api_keys.label`**. Everyone else sees no links, and pages and endpoints answer 404.
Payments and existing API keys must work on the schema before V79.

`available(player) = flag enabled OR player holds apps.preview`

- Explorer: `developerAppsAvailable(viewer)` in `lib/developerApps/gate.ts`.
- REST: `DeveloperAppGate.require(UUID player)`, which reads the player's stored
  Explorer roles, including roles held through groups. It fails closed.
- An app request needs the gate to pass for both the app's responsible player and
  the grant's approver, so turning the flag off stops public use at once.

Other permissions: `apps.review` (review queue and decisions), `apps.suspend`
(suspend, resume, address exemption), `apps.trace` (addresses, contacts, activity
search).

## Rules

- A responsible player needs a row in `explorer_identity`. A firm's app needs its
  responsible player to be the firm's active proprietor. Both are checked on every
  app request, so losing either pauses the app without a stored state.
- An app with no approved version works only for its responsible player: they alone
  can grant it access, on accounts they control. It uses the newest version.
- A player can be responsible for at most 10 apps that are not deleted: 409 `APP_LIMIT`.
- App names, labels, `customerRef`, contacts and the hosting provider refuse control and
  format characters (Unicode Cc and Cf). `description`, `permissionReason` and review notes
  also allow line breaks.
- A personal grant needs the approver to own the unarchived PERSONAL account. A firm
  grant needs the approver to be the active proprietor of the firm that owns the
  account. Both are checked on every request. No other account type can be granted.
- Permissions are `balance.read`, `transactions.read` and `payments.create`. A grant
  gets the permissions of the version in force. A later version never widens it.
- `payments.create` needs `payment_limit` and `daily_limit`, both above zero, and
  leaves the grant `PENDING` until the approver confirms it in game. Lowering a cap
  applies at once. Raising one needs a new grant.
- One live (`PENDING` or `ACTIVE`) grant per app and account. A new approval ends the
  previous one only when the new one becomes active.
- Payments run through `TransferService`. The grant row is locked before balances,
  the cap is checked under that lock, and a replayed idempotency key counts once. The
  ledger initiator is the approver, and `api_activity` names the app and grant.
- A payment from an address the app has not declared, or from an unknown address, is
  refused with 403 `ADDRESS_NOT_DECLARED` unless staff exempted the app. Reads are
  allowed. The first use of each undeclared address raises one `address.undeclared` event.
- Ranges are at most `/24` for IPv4 and `/48` for IPv6. Private, loopback and other
  special-use ranges are refused.
- Secrets are compared in constant time, shown once and never logged. Webhook signing
  keys are stored because signing needs them, and no read returns them.

## Source address

Only `X-Envoy-External-Address` counts, because the gateway overwrites it. Never fall
back to `getRemoteAddr()` or `X-Forwarded-For`: store NULL. Explorer sends its own
trusted value as `X-Acting-Player-Address`, accepted only with a SERVICE key.

`ApiActivityRecorder` (REST, `service/`) is the only writer:

```java
/** In the payment's transaction. No-op while the flag is off. A failure rolls the payment back. */
void recordPayment(long txnId);
/** After any other non-GET request, from an interceptor. A failure is logged only. */
void recordChange(int status);
/** Every authenticated request. Buffered in memory and flushed on a schedule. */
void countAddress();
```

It takes the caller, route and address from the current request. The caller is a
`VerifiedToken` or an `AppCaller(appId, credentialId, grantId, approverUuid)` principal.
An idempotent replay writes no second payment row.

## App-facing API

`Authorization: Bearer hbapp_<credentialId>_<secret>`, where the secret is 32 random
bytes in base64url. Grant routes also need `X-Grant-Id: <grant public_id>`.

App credentials get the single authority `APP`. `/api/v1/app/**` accepts only `APP`,
and every other authenticated route refuses it. API keys cannot call `/api/v1/app/**`.

| Method and path | Purpose |
|---|---|
| `GET /api/v1/app` | The app, its state and permissions |
| `GET /api/v1/app/grants?after=&limit=` | The app's grants, by ascending id |
| `GET /api/v1/app/grants/{grantId}` | One grant |
| `POST /api/v1/app/links` `{customerRef, expiresInMinutes?}` | Customer link, default 1 day, at most 7 |
| `GET /api/v1/app/account` | Account id and name; the balance needs `balance.read` |
| `GET /api/v1/app/transactions` | As the existing feed; needs `transactions.read` |
| `POST /api/v1/app/payments` `{toAccountId, amount, memo?}` | Needs `payments.create` and `Idempotency-Key` |

Rate limits are per app. Errors use the existing envelope. Codes: `APP_SUSPENDED`,
`APP_PAUSED`, `GRANT_NOT_FOUND` (also another app's grant), `GRANT_NOT_ACTIVE`,
`PERMISSION_NOT_GRANTED`, `SPENDING_LIMIT_EXCEEDED`, `ADDRESS_NOT_DECLARED`.

## Links

- Reusable: `/connect/{app public_id}`
- Customer: `/connect/{app public_id}?link={token}`

After a decision, the browser goes to the version's `return_url`, if set, with
`status=approved|pending|declined` and, when created, `grant_id`.

## Explorer to REST

SERVICE key plus `X-Acting-Player`, which these routes require. REST checks the gate
and ownership again. Explorer checks staff permissions, as for other admin routes.
Explorer reads through its own SQL layer and sends every write here. JSON fields are
the camelCase column names, app and grant ids are `public_id`, and money is a string.
`permissions` is a JSON array of permission names in every request, response and event;
only the database column is comma-separated. Optional fields may be null or left out.
Only the app's responsible player may manage it.

Player routes, under `/api/v1/admin/developer`:

| Method and path | Body → result |
|---|---|
| `POST /apps` | version fields, `ownerFirmId?` → `{appId}` |
| `PUT /apps/{appId}/draft` | version fields → 204. Creates or edits the open draft |
| `POST /apps/{appId}/submit` | `{termsVersion}` → 204. 409 `TERMS_OUTDATED` |
| `DELETE /apps/{appId}` | 204. Ends grants and credentials |
| `POST /apps/{appId}/credentials` | → `{credentialId, token}`. At most 2 live |
| `DELETE /apps/{appId}/credentials/{credentialId}` | 204 |
| `POST /apps/{appId}/addresses` | `{cidr, label?}` → `{addressId, cidr}`. At most 20 |
| `DELETE /apps/{appId}/addresses/{addressId}` | 204 |
| `POST /apps/{appId}/domains` | `{host}` → `{code}`, published at `/.well-known/hibernia-app.txt` |
| `POST /apps/{appId}/domains/{host}/verify` | → `{verified}` |
| `PUT /apps/{appId}/webhook` | `{targetUrl, active}` → `{secret?}`, only when created |
| `POST /apps/{appId}/webhook/secret` | → `{secret}` |
| `DELETE /apps/{appId}/webhook` | 204 |
| `POST /apps/{appId}/webhook/test` | 202 |
| `POST /connect/{appId}` | `{decision: approve or decline, versionId, linkToken?, accountId, paymentLimit?, dailyLimit?, expiresInDays?}` → `{grantId?, status, returnUrl?}` |
| `PATCH /grants/{grantId}` | `{paymentLimit, dailyLimit}`, lower only → 204 |
| `POST /grants/{grantId}/revoke` | 204. Approver or the firm's current proprietor |
| `POST /keys` | `{type: PERSONAL or BUSINESS, firmId?, accountId?, label?}` → `{keyId, token, expiresAt}` |
| `POST /keys/{keyId}/reissue` | → `{keyId, token, expiresAt}` |
| `POST /keys/{keyId}/revoke` | 204 |
| `PATCH /keys/{keyId}` | `{label}` → 204 |

`versionId` is the number of the version the player was shown, and is required for both
decisions. It must be the version in force (the live one, or the newest when none is
approved), otherwise 409 `VERSION_CHANGED` and the link token stays usable. The returned
`status` is lower-case: `approved`, `pending` or `declined`.

Key routes follow the same rules as `ApiKeyServiceImpl` in treasury-api-plugin and need
no in-game confirmation.

Staff routes, under `/api/v1/admin/apps/{appId}`:

| Method and path | Body |
|---|---|
| `POST /versions/{versionId}/decision` | `{decision: APPROVE, REJECT or REQUEST_CHANGES, note?}`. The note is required unless approving. Reviewers cannot decide their own app |
| `POST /suspend`, `POST /resume` | `{reason}` |
| `PUT /address-exemption`, `DELETE /address-exemption` | `{reason}` |

## In game

`/treasuryapi apps` lists the player's pending grants, with the app, account and caps.
`/treasuryapi apps confirm <grantId>` and `decline <grantId>` decide one. The plugin
locks the grant row, repeats the approver and app checks, and writes the grant and its
event in one transaction. Pending grants expire after 24 hours.

## Events and webhooks

`grant.approved`, `grant.pending`, `grant.declined`, `grant.changed`, `grant.revoked`,
`grant.expired`, `app.approved`, `app.rejected`, `app.changes_requested`,
`app.suspended`, `app.resumed`, `address.added`, `address.undeclared`, `webhook.test`.

Write the event in the transaction that makes the change. Set `delivery_status` to
`PENDING` when the app has an active webhook, otherwise `NONE`. The body is
`{id, type, createdAt, appId, grant?}`. `grant` is
`{id, status, playerUuid, playerName, accountId, accountName, permissions, paymentLimit, dailyLimit, expiresAt, customerRef}`.
Delivery uses the existing signature headers, target checks, retries, lock and
auto-disable rules. `address.added` and `address.undeclared` also notify staff through
the REST API's Discord webhook helper when one is configured.

## Rollout

1. Merge V79 on its own. The plugins apply it at the next server restart.
2. Let the REST API's database user write to the new tables: `SELECT, INSERT, UPDATE,
   DELETE` on `developer_*`, `api_activity`, `api_address_usage` and `api_keys`, and
   `SELECT` on `explorer_identity` and the `explorer_role*` and `explorer_group*` tables.
   Without write access, API payments fail once activity logging is on.
3. Deploy the REST API and Explorer. Optionally set `APPS_STAFF_DISCORD_WEBHOOK` for staff alerts.
4. Turn on `treasury.api_activity_log` and follow **Turning on the activity log** in
   `economy-explorer/docs/admin/developer-apps.md`.
5. Test with roles that hold `apps.preview`, with `treasury.developer_apps` off.
6. Before turning on `treasury.developer_apps`, approve the terms in
   `economy-explorer/docs/developer-terms.md` and remove their draft notice, and update
   `docs/guides/api.md`, which says keys are only issued in Minecraft.

The guide for developers and customers is `economy-explorer/docs/developer-apps.md`. It is
served at `/me/developer/apps/guide` behind the same gate, and is left out of `/docs`.

Grant expiry and webhook delivery run only while the webhook dispatcher is enabled. A ban
does not pause a player's apps: suspend them on the app's page.
