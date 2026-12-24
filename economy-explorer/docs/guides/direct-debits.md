---
title: Direct debits
order: 4.5
description: Let a business charge your personal account, up to a limit you approve, and cancel any time.
---

# Direct debits

A direct debit lets a business or government department collect payments from your personal account
after you approve the amount or spending limit. Check the firm, reference,
amount and payment schedule before you agree.

> [!NOTE]
> If `/business debit` says direct debits aren't available yet, staff have
> disabled the feature on your server.

## Review your agreements

Open [Direct debits](/me/direct-debits) in Explorer. Select an agreement to
see its terms, next payment and collection history. Reserved payments count
towards the cap while they settle. Choose **My businesses** to see agreements
for firms where you have financial access. Select a pending request to **Approve** or **Decline** it while signed in with your linked player.
The number beside Direct debits counts requests that still need your answer.
You can also use the commands below.

**Held** means staff paused new charges. You can still revoke the agreement.
Contact staff to release a hold. A payment that was already reserved can still
settle. **Suspended** means the business missed collections and you can resume
the agreement yourself.

## Choose a payment schedule

- **Recurring**: a fixed amount taken automatically once a day, week or month. Good
  for subscriptions and rent.
- **On demand**: the business charges you whenever it needs to, but the total in one
  day, week or month can't go over the limit you approved. Good for a tab at a shop
  or a gym that bills per visit.

Periods follow server time (UTC). Days start at midnight, weeks start on Monday and
months start on the 1st.

## If you're the customer

When a business asks you to set one up, you'll see what it wants to take and what
for, with **[Approve]** and **[Decline]** buttons. You can also answer with commands:

```text
/business debit accept 12
/business debit reject 12
```

You can receive a request while offline. On login you get a count and up to
three prompts. Requests expire after 7 days, including time spent offline. See everything you've approved or been asked to approve:

```text
/business debits
```

Use the number shown beside the request. For example, to cancel direct debit
`12`, run the following command. Cancellation stops new charges. A payment
already in progress can still finish, even after a server restart.

```text
/business debit revoke 12
```

If you are online, you get a message when a payment is taken. Payments come from your personal
account only, never a business you belong to.

> [!WARNING]
> If a recurring payment fails because you don't have enough money, it's retried
> hourly, with up to 3 attempts in total that period. If all attempts fail for
> 3 periods in a row, the direct debit is **suspended**. Nothing is taken until you resume it with
> `/business debit resume 12`. Missed payments aren't taken later.

## If you run a business

The proprietor and staff with `money.spend` or `money.authorize` can manage firm
direct debits. Existing agreements continue if the employee who set them up
leaves or loses permission.
Payments go to the account that was your firm's default when you sent the request.
Changing the default later leaves the agreement in place. Give a clear
reference so the customer knows what they're approving.

Ask for a recurring payment of 50 every week:

```text
/business debit propose recurring Acme Steve weekly 50 Weekly rent for plot 14
```

Ask to charge up to 200 a month, on demand:

```text
/business debit propose ondemand Acme Steve monthly 200 Bar tab
```

Once Steve approves, recurring payments are taken automatically, starting at
the next collection check (normally within a minute). The next payment falls
at the start of the next UTC period. Approving a weekly payment on Sunday can
mean paying again on Monday.

For on-demand payments, charge when you need to. The memo is optional.

```text
/business debit charge Acme 12 35 Two drinks
```

The reply tells you how much of the limit is left this period. A charge that would
go over the limit is refused, and so is a charge Steve can't afford.

For example, after a charge of 35 against a monthly limit of 200, you can
collect another 165 that month. A charge of 165.01 is refused in full.
The limit resets on the first day of the next month.

To review your firm's open requests and agreements, then cancel one, use the
firm name and the number from the list.

```text
/business debit list Acme
/business debit cancel Acme 12
```

To change the amount or limit, cancel the old direct debit and propose a new one.
The customer approves the new terms.

## If commands are unavailable

While staff pause direct debits, automatic collection stops and you can't
approve, charge or cancel through the commands. Contact staff if you need to
stop a payment during a pause. When service resumes, an overdue agreement can
collect once for the current period. Skipped periods aren't billed together.

## Check a payment

Payments show in both accounts' transaction history as
`Direct debit: <firm> — <reference> #<number>`, ending with the agreement's number. A
charge sent with a memo shows it in brackets before the number.
They also reach any [webhooks](/docs/guides/webhooks) your firm has set up, tagged with
the `business-direct-debit` plugin system.
