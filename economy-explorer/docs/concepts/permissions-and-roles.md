---
title: Permissions & roles
order: 2
description: Who can do what — firm roles and their permissions, members vs. authorizers, and staff-only commands.
---

# Permissions and roles

A lot of commands check whether you're *allowed* before they do anything. If a command
seems to do nothing, the usual reason is that you don't have access yet. Here's how
access works.

## Firm roles

During rollout, keep using ADMIN, FINANCIAL and CHESTSHOP until the Access tab appears.
If Access is read-only for the proprietor, role changes are temporarily paused.
Once editing opens, new firms start with proprietor-only role editing. Existing
ADMIN roles keep their editing rights.

Every employee has one role. Lower rank numbers come first in the promotion order.
Only the actions selected for the role grant access. The proprietor has full access
through ownership and alone can transfer or disband the firm.

Open **Firms → your firm → Access** in Explorer to see each role, its employees
and its permissions. Select a role or choose **New role**. Search by description
or node, for example `chestshop.*`. Tick individual permissions or grant the
visible group. The search pattern selects existing nodes only. Future additions
are never granted automatically.

**Granted** includes access provided by another node. For example, `money.spend`
includes `finance.read`, which includes `finance.balance` and `finance.history`.
The checkbox shows the direct grant. To remove an implied permission, also
remove its source. Use **Changed** to review additions and removals, then
**Save role**. **Reset** discards your edits.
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

| Action | What it allows |
|---|---|
| `staff.invite` | Invite employees |
| `staff.rescind` | Withdraw pending offers |
| `staff.remove` | Dismiss employees |
| `staff.assign` | Assign any non-owner role, including roles with full control |
| `staff.promote` | Promote another employee one rank |
| `staff.demote` | Move an employee down one rank |
| `roles.manage` | Edit all roles and permissions, including your own |
| `profile.hq` | Change headquarters |
| `profile.discord` | Change the Discord invite |
| `finance.balance` | Check individual account balances in game |
| `finance.history` | Read firm and account transaction history in game |
| `finance.read` | Read all finances, including Explorer statements and exports |
| `money.spend` | Spend funds and manage recurring payments |
| `money.authorize` | Authorize Treasury operations and spend funds |
| `account.create` | Open new firm accounts |
| `account.alias` | Set or clear shop aliases |
| `account.default` | Change the default firm account |
| `account.archive` | Archive accounts and sweep their balance |
| `chestshop.create` | Create shop signs for the firm |
| `chestshop.destroy` | Remove shop signs and break protected shops |
| `chestshop.stock` | Open and restock shop containers |
| `sales.read` | Inspect sales and customer details in game |
| `sales.summary` | Read summary reports in game |
| `sales.export` | Open the detailed Explorer sales report and get its link in game |
| `sales.configure` | Configure sales notifications |
| `webhook.manage` | Subscribe to firm notifications |

### What changed for existing firms

Employees keep their assigned roles. The migration uses each role’s actual
permissions, including customised and renamed roles. Existing Co-Proprietors
with `ADMIN` keep `roles.manage`. In new firms only the proprietor starts with
role editing rights.

Existing `ADMIN` roles keep editing, staff,
profile, financial, sales and webhook access. Existing `FINANCIAL` roles keep
spending, finance, sales reporting and webhook access. Each `CHESTSHOP` grant
becomes `chestshop.create`, `chestshop.destroy` and `chestshop.stock`. Combined roles keep the union of their grants.
`DEFAULT` adds no powers. The three old grant names `ADMIN`, `FINANCIAL` and
`CHESTSHOP` still work as bundles in permission commands. Removing a bundle removes all of its actions, including shared ones.
For individual adjustments, use the action names above.

For an accountant, select just `finance.read`. For a stock clerk, select
`chestshop.stock`. Grant `chestshop.create` separately to let them build shops. Shops that buy goods can still pay customers from the firm.
Existing firm direct debits continue after staff changes. Personal access
to the firm's records follows the current role.

## Members vs. authorizers

Shared accounts — both **[business](/docs/concepts/accounts-and-money#business-accounts)**
and **[government](/docs/concepts/accounts-and-money#government-accounts)** — use the same
three access tiers, **viewer < member < authorizer**. What each tier may do differs a
little by the kind of account:

- A **viewer** is always read-only: they can see the account's balance and transactions
  but never spend or manage it.
- Across all current and future firm accounts, `finance.read` grants viewer,
  `money.spend` grants member and `money.authorize` grants authorizer.
  Higher tiers include lower ones. Revoke every spending tier to make a role
  read-only. Adjust roles to change account access.
- On a **government** account, **members** can view *and* spend, and **authorizers** can
  manage viewers/members only with `treasury.gov.account.manage`. Managing
  authorizers requires `treasury.gov.admin`; both need the base `treasury.gov` node.

The common thread: each tier sees at least as much as the one below it, and the rights to
*spend* and to *manage access* are kept to a trusted few.

## Staff and operator commands

Some commands aren't for everyone:

- **Government** commands require their permission nodes and the appropriate
  department-account relationship, unless a staff override applies.
- **Operator** commands — like `/eco` (adjusting balances) and `/tax` — are for server
  admins and won't appear for normal players.

Throughout the reference, these are flagged with notes like "needs staff.invite" or
"operators only".

## Website permissions

Explorer roles are separate from firm roles and in-game command permissions.
Everyone signed in receives the configured **player** baseline. Initially it lets
you read your own information and accounts shared with you directly or through a
synchronized LuckPerms group. Firm membership exposes the roster; proprietor or
a financial tier is needed for firm financials. This is the website's rule: in game,
`/business staff list` shows any firm's staff to any player.

The initial **government** role adds department records for related accounts;
**moderator** permits global read-only investigation; **admin** includes
administrative actions. Administrators can change these bundles or create new
roles, and roles combine. A role name alone does not guarantee an action: the
stored permissions and, where required, account relationship determine access.
The retired website `viewer` role now means player, not global investigation.

Public balances and aggregate market data stay public. Private histories may be
read by authorized staff as well as their owners and shared-account users. Linking
your Minecraft identity lets Explorer check those relationships; it does not
grant a staff role. See [Using the Explorer](/docs/guides/using-the-explorer).

## Where to go next

- Put roles into practice: **[Hiring & managing staff](/docs/guides/hiring-staff)**.
- How accounts hold the money these permissions guard:
  **[Accounts & money](/docs/concepts/accounts-and-money)**.
