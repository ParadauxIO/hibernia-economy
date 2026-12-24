---
title: Setting up a business
order: 2
description: Register a firm, hire and organise staff, fund its accounts, and pay people — all in-game.
---

# Setting up a business

A **firm** is your company on the server. Once you create one it gets its own bank
account, can employ other players, and can own ChestShops. This guide takes you from
nothing to a running business with staff and money.

Everything below uses the `/business` command. It also answers to `/firm` and
`/company` if you prefer.

> [!NOTE]
> You can own up to **3 firms** by default. Pick a **single-word** name of letters and
> digits (you can also use `_`, `.`, or `-`) — e.g. `Acme`, `RedStone`, `North_Mining`.
> Spaces and other symbols won't work: a name that contains them is refused. The name is
> 2–32 characters and **can't start with a digit**.

## Choose an available name

Firm names must be available among active firms and disbanded firms whose names
have not been released. Disbanding keeps the name reserved until an administrator
explicitly releases it. The server can also reject names through its configured
blocked-name list.

There is no shared reservation namespace across firms, players, account labels
and shop aliases. Account labels can repeat across firms, but not within one firm;
use account IDs to distinguish them.
Shop aliases have their own uniqueness and permanent reservation rules, described
in [ChestShops for your firm](/docs/guides/chestshop-business#shop-aliases).

## Create your firm

```text
/business create Acme
```

That's it — you're now the **proprietor** (owner) of Acme. Creating the firm also:

- sets up five starter **roles** for your staff (Proprietor, Co-Proprietor, Manager,
  Supervisor, Employee), and
- opens a **corporate bank account** for the firm.

Check it any time with:

```text
/business info Acme
```

## Put money in the firm

Your firm starts with an empty account. Move some of your own money into it:

```text
/business deposit Acme 5000
```

See how much the firm is holding:

```text
/business balance Acme
```

> [!TIP]
> `deposit` uses the firm's **default** account, and `balance` shows the combined total
> of all the firm's accounts. Once you have more than one account (see
> [below](#using-more-than-one-account)) you can target a specific one.

## Hire staff

Hiring is a two-step handshake. You send an offer; the player accepts it.

You (as owner or with staff.invite) send the offer:

```text
/business offer Acme Steve
```

Steve accepts:

```text
/business offer accept Acme
```

> [!WARNING]
> An offer **expires after 5 minutes**. If Steve doesn't accept in time, just send it
> again. You can also pull it back early with `/business offer rescind Acme Steve`.

The firm's owner cannot be hired as an employee of their own firm; owners already
have full control. New hires join on the lowest role, **Employee**. To see who works for you:

```text
/business staff list Acme
```

To let someone go — or to leave a firm yourself:

```text
/business fire Acme Steve     # you remove an employee
/business resign Acme         # you quit a firm you work for
```

## Roles and permissions

> [!NOTE]
> Per-action permissions are being rolled out. Until the **Access** tab appears on your
> firm's page in Explorer, roles use three bundles instead: `ADMIN`, `FINANCIAL` and
> `CHESTSHOP`. Role commands refuse individual action names such as `money.spend`, and
> a role with `ADMIN` can edit roles. See
> [Permissions and roles](/docs/concepts/permissions-and-roles#firm-roles) for what
> each bundle covers.

Every employee has one role. Lower rank numbers come first in the promotion order.
Only the actions selected for the role grant access. The proprietor has full access
through ownership and alone can transfer or disband the firm.

Open **Firms → your firm → Access** in Explorer to see each role, its employees
and its permissions. Select a role, review the gains and losses and save.
If someone else changed access, reload before editing again.
Reassign every employee before deleting a role. A recreated role starts fresh.

**Give role editing only to people you trust with all the firm's money.**
Someone with `roles.manage` can give themselves any firm permission.
Someone with `staff.assign` can assign any non-owner role, including one
that grants full control. Assigning a role never transfers ownership.

New firms have five ranks. The proprietor starts with exclusive editing rights.
Co-Proprietors can manage staff, edit the profile, authorize payments, read sales,
configure sales notifications and subscribe to webhooks. Managers can spend,
read sales and subscribe to webhooks. Supervisors operate shops. Employees
start with no special permissions. New hires join the lowest rank, so review
that role before inviting anyone.

See the [full permission list and migration guide](/docs/concepts/permissions-and-roles).

## Pay your staff

Pay a wage straight from a firm account to a player:

```text
/business account pay player Acme <accountId> Steve 1000
```

Find the `<accountId>` with `/business account list Acme` (see next section). Paying
out requires the **money.spend** or **money.authorize** permission (or being the proprietor).
Spending access covers every firm account. You can delegate opening accounts with
`account.create` and choosing the default with `account.default`. Each permission
works independently of spending access.

## Using more than one account

Bigger firms often split money across accounts — wages, supplies, profit. List what
you have:

```text
/business account list Acme
```

Each account shows an **ID**, whether it's the default, and a short **shop code**
(you'll use that in the [ChestShop](#connect-a-chestshop-to-your-firm) section).

Create another account and make it the default if you like:

```text
/business account create Acme Wages
/business account setdefault Acme <accountId>
```

Move money in and out of a specific account:

```text
/business account deposit Acme <accountId> 2000
/business account withdraw Acme <accountId> 500
```

> [!NOTE]
> **Who has access.** Grant `finance.read` for read-only access across all accounts.
> Staff with `money.spend` can also spend. Staff with `money.authorize` can also
> authorize payments. Change their role or its permissions to adjust access.

## Connect a ChestShop to your firm

A ChestShop normally pays the player who built it. To make a shop pay **your firm**
instead, put the firm account's **shop code** on the top line of the shop sign.

1. Run `/business account list Acme` and note the shop code for the account you want
   (it looks like `B:G` — copy it exactly; it isn't simply the account number).
2. When you build the shop sign, set the **first line** to that code:

```text
B:G
64
100:90
DIAMOND
```

Now every sale routes into that firm account instead of your personal balance. To
build firm shops, an employee needs the **chestshop.create** permission — the **Supervisor**
role has it by default, and the firm owner can always build firm shops.

> [!TIP]
> See [Selling with ChestShops](/docs/guides/chestshop-basics) for the complete
> sign walkthrough and [firm shop aliases](/docs/guides/chestshop-business#shop-aliases)
> for memorable `A:alias` signs.

## Hand the firm to someone else

Selling or passing on the business? Ownership transfers in a confirmed handshake:

```text
/business transfer begin Acme Steve        # you start it (gives you a code)
/business transfer confirm Acme Steve <code>   # you confirm with that code
/business transfer complete Acme Steve     # Steve accepts and becomes owner
```

When the transfer completes, the previous owner's employment in the firm ends and
their access to the firm's accounts is removed. Everyone else on staff keeps their
role. To keep the previous owner on staff, the new owner sends them a job offer
after the transfer.

## Reusing a disbanded firm's name

Disbanding a firm keeps its name reserved. An administrator can explicitly release
it with `/business admin releasename <firmId>`, using the disbanded firm's numeric
ID from `/business info <firm>`. Only then can a new firm or rename reuse the name.
Active firms cannot have their names released. Names remain case-insensitively unique
among active firms and disbanded firms whose names have not been released.

The old firm keeps its name and history; reuse does not transfer its accounts,
staff, or ownership. Name lookups prefer the active firm. Use the old firm's
numeric ID to refer to its history or resume an incomplete disband after reuse.

## What's next

- Browse every money command in the **[Treasury reference](/docs/reference/treasury)**.
- Every `/business` subcommand in one place: the
  **[Business reference](/docs/reference/business)**.
