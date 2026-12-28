---
title: Developer apps
order: 27
description: Reviewing developer apps, suspending them, tracing API activity by address, player, app, key or transaction, turning on the activity log, and testing the feature before opening it to players.
---

# Developer apps

A developer registers an app in the Explorer and staff approve it. Customers then
grant the app limited access to one account.

## Permissions

V79 adds four permissions and grants them to the admin role. Add them to other
roles under **Admin → Roles**.

| Permission | Allows |
|---|---|
| `apps.preview` | Use developer apps and web API keys before they are open to everyone. |
| `apps.review` | Open **Admin → Developer apps**, approve, reject or request changes. |
| `apps.suspend` | Suspend and resume apps, and exempt them from the server address rule. |
| `apps.trace` | See addresses, contacts and grants, and search API activity. |

Give `apps.suspend` together with `apps.review`: the app list needs `apps.review`.

## Reviewing an app

Open **Admin → Developer apps**. **Waiting for review** lists submitted versions,
the longest waiting first. Open an app to compare the submitted version with the
approved one.

Before approving, check:

- the permissions asked for match what the app does, above all `payments.create`
- the return URL belongs to the developer
- the responsible player, and the firm for a firm's app
- which domains are verified

Then choose one:

- **Approve.** This version comes into force. Existing grants do not gain new
  permissions.
- **Request changes.** The developer edits and submits again.
- **Reject.** The version is refused.

A note is required unless you approve, and the developer sees it. You cannot
decide on an app you are responsible for.

> [!NOTE]
> The app's website, Discord server and source code links are shown for review.
> Contacts are shown only with `apps.trace`. The Discord handle is typed by the
> developer and is not verified.

## Suspending and resuming

On the app's page, give a reason and choose **Suspend app**. Every request from
the app is refused until you resume it. Resuming also needs a reason.

Payments are refused from an address the app has not declared. If an app cannot
declare its addresses, you can give it an exemption with a reason. Remove the
exemption when it is no longer needed.

## Tracing activity

With `apps.trace`, open **Admin → API activity** and search by:

| Search by | Enter | Finds |
|---|---|---|
| IP address | A full IPv4 or IPv6 address | Requests from it, and every key and app seen on it |
| Player | Name or UUID | Requests made as key owner, grant approver or acting player |
| App | App id, or its exact name | The app's requests |
| API key | Key number | The key's requests |
| Transaction | Transaction number | The request that made the payment |

The page also lists keys seen on several addresses. With `api_keys.read` and
`apps.trace`, **Admin → API keys** shows each key's addresses and activity.

> [!CAUTION]
> Hosting providers often share one address between many customers. A shared
> address is not proof that two keys or apps belong to the same person.

The record has limits:

- Only payments and other changes are listed. Reads are counted per address.
- Nothing is recorded while `treasury.api_activity_log` is off, so an empty
  result does not mean nothing happened.
- An address is blank when the gateway did not supply one.

Every view is recorded in the audit log. The audit log does not record the
address you searched for.

## Turning on the activity log

1. Check that the plugins have applied migration V79 and that the REST API is
   deployed with activity recording.
2. Open **Admin → Feature flags** and enable `treasury.api_activity_log`.
3. Make a test payment through the API, then search for its transaction number.

## Testing before release

Leave `treasury.developer_apps` off. Players with `apps.preview` can still use
developer apps and web API keys; everyone else sees no links and gets a 404.

1. Give a tester a role with `apps.preview`.
2. The tester registers an app and submits it.
3. A different staff member with `apps.review` approves it.
4. The tester grants the app access to an account and makes an API request.
5. Enable `treasury.developer_apps` to open the feature to every player.

Turning the flag off again stops public use at once. The staff pages do not
depend on it.
