---
title: Hiring & managing staff
order: 3
description: Offer jobs, build a role hierarchy, and promote, demote, or remove employees.
---

# Hiring and managing staff

Once your firm exists you can bring other players on board, organise them into roles,
and control what each role is allowed to do. This guide assumes you've already
[created a firm](/docs/guides/setting-up-a-business) — examples use a firm called
`Acme`.

## Offer someone a job

Hiring is a two-step handshake: you send an offer, the player accepts it.

You (the owner, or anyone with `staff.invite`) send the offer:

```text
/business offer Acme Steve
```

`/business hire Acme Steve` does the same thing. Steve then accepts:

```text
/business offer accept Acme
```

> [!WARNING]
> Offers **expire after 5 minutes**. The inviter must still have hiring permission
> when the player accepts. The proprietor or staff with `staff.rescind` can withdraw
> an offer with `/business offer rescind Acme Steve`. Steve can decline with
> `/business offer reject Acme`.

New hires start on your lowest role (**Employee** by default). See your team any time:

```text
/business staff list Acme
```

## Understand roles

> [!NOTE]
> Per-action permissions are being rolled out. Until the **Access** tab appears on your
> firm's page in Explorer, roles use three bundles instead: `ADMIN`, `FINANCIAL` and
> `CHESTSHOP`. Role commands refuse individual action names such as `money.spend`,
> `/firm assign` and `/firm access` are not available yet, and a role with `ADMIN` can
> edit roles. See [Permissions and roles](/docs/concepts/permissions-and-roles#firm-roles)
> for what each bundle covers.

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

## Promote and demote

Use `staff.promote` or `staff.demote` to move someone one rank at a time.
Use `staff.assign` to assign a role directly. Inspect a permission by player and action, including offline staff.
The answer applies to every account in the firm.

```text
/business staff promote Acme Steve
/business staff demote Acme Steve
/firm assign Acme Steve Manager
/firm access Acme Steve money.spend
```

## Build your own roles

Suppose you want a **Treasurer** who can spend firm money. First open **Firms →
Acme → Access** in Explorer. On a new firm, select **Employee**, change its rank
from 5 to 7 and save. This leaves rank 6 free for Treasurer while new hires
still start as Employees. On a customised firm, check the ranks before choosing
an unused number.

Choose **New role**, enter **Treasurer** at rank 6, search for `money.spend` and
tick it. Review the implied access and select **Save role**. You can also create
the role and grant the permission in game after making space in the ranks.

```text
/business staff role create Acme Treasurer 6
/business staff role permission add Acme Treasurer money.spend
```

Before promoting someone, check the next role’s permissions. In this example,
promoting an Employee makes them a Treasurer with spending access. To review
your roles and grants, run these commands.

```text
/business staff role list Acme
/business staff role permission list Acme Treasurer
```

You can also `rename` and `delete` roles — see the
[Business reference](/docs/reference/business#roles).

## Remove someone

To let an employee go, or to leave a firm you work for:

```text
/business fire Acme Steve     # you remove an employee (needs staff.remove)
/business resign Acme         # you quit a firm you work for
```

## Where to go next

- Give your staff money to work with: **[Business accounts](/docs/guides/business-accounts)**.
- Every `/business` command: the **[Business reference](/docs/reference/business)**.
