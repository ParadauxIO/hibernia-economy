---
title: Business
order: 2
description: Every /business command — firms, staff, roles, accounts, money, and tax.
---

# Business

**Business** lets players form companies — *firms* — that can hold money, employ other
players, and own ChestShops. It turns a solo player's wallet into a company with shared
accounts, defined roles, and staff. It works hand-in-hand with
[Treasury](/docs/reference/treasury), which holds the actual money.

**Made by** Paradaux, built in-house for the Minecraft Cities Network (DemocracyCraft &
StateCraft) so players can run real businesses inside the economy.

Everything you can do with a firm is below. The base command is `/business`, and it also
answers to `/firm`, `/company`, `/db`, and `/democracybusiness`.

> [!NOTE]
> `<angle brackets>` are required, `[square brackets]` are optional — don't type the
> brackets. Firm names are a **single word** of letters and digits (you can also use
> `_`, `.`, or `-`) — e.g. `Acme`, `RedStone`, `North_Mining`. A name with spaces or other
> symbols is refused rather than cleaned up. A name is 2–32 characters
> and **can't start with a digit**. Where a command asks for `<accountId>`, use an ID from
> `/business account list`.

## Firms

| Command | What it does |
|---|---|
| `/business create <firm>` | Create a firm — you become its owner. Sets up starter roles and a corporate account. |
| `/business info <firm>` | Show a firm's owner, balance, HQ, and details. |
| `/business list` | List the firms you're part of. |
| `/business list <player>` | List a player's firms. |
| `/business list all [page]` | List every firm on the server. |
| `/business baltop [page]` | Rank firms by their collective live account balances (`business.baltop`, default everyone). |
| `/business disband <firm>` | Ask to close a firm you own — prompts for confirmation first. |
| `/business disband <firm> confirm` | Confirm and actually close the firm. Its money returns to you and the firm is archived. |
| `/business attribute set hq <firm> <plot>` | Set the firm's headquarters to a plot you own. |
| `/business attribute set discord <firm> <url>` | Set the firm's Discord invite link. |
| `/business wrapped [firm]` | Open a firm's year-end Wrapped recap — see [Firm Wrapped](#firm-wrapped). |

```text
/business create Acme
/business info Acme
/business disband Acme
/business disband Acme confirm
```

> [!CAUTION]
> `disband` is permanent. Make sure the firm's accounts are emptied the way you want
> first — see [Accounts](#accounts).

A firm with an overdrawn account (a negative balance) cannot be disbanded: the command
names the account so it can be cleared first. Disbanding also ends the firm's current
employment, withdraws pending invites and ownership transfers, and cancels its open
direct-debit mandates; each affected payer is told their direct debit was cancelled. A disbanded firm takes no new hires.

If a payout fails, the firm can already be archived while the affected account
remains linked. The command reports an incomplete disband rather than success.
Have staff investigate the reported accounts, then rerun the disband to resume
remaining payouts. Use the firm's numeric ID if its name has since been released
and reused. Do not manually duplicate a payout that already settled.

### Staff overrides

A handful of commands let server staff (operators / the DOC) act on **any** firm,
bypassing firm roles and proprietorship entirely. These are operator-only and meant for
moderation — see [Permission nodes](#permission-nodes).

| Command | What it does |
|---|---|
| `/business admin disband <firm>` | Force-disband a firm (no owner confirmation). |
| `/business admin releasename <firmId>` | Release a disbanded firm's reserved name for reuse; preserves its history. Requires the numeric ID. |
| `/business admin rename <firm> <newname>` | Rename a firm. |
| `/business admin set hq <firm> <plot>` | Set any firm's HQ plot. |
| `/business admin set discord <firm> <url>` | Set any firm's Discord invite. |
| `/business admin set proprietor <firm> <player>` | Transfer the firm and its linked account ownership and access to a new proprietor. |
| `/business admin chatspy [firm]` | Toggle chat oversight for all firms or the named firm; requires CarbonChat and `business.admin.chatspy` (operator default). |

### Firm Wrapped

Your firm's year in review. Firm Wrapped is a short recap of the firm's season on its own
accounts: money in and out, chest shops, and a closing summary. It opens as a window with
several pages and Back, Next and Close buttons.

```text
/firm wrapped Acme
/firm wrapped
```

The firm's owner and its current staff can open it. With no firm name, the command opens
the recap if you are in exactly one firm that has one, and lists your firms to pick from
if there are several. If you aren't in the firm, or it has no recap, the command says
there is no Wrapped you can open for that firm; it doesn't say which.

Firm Wrapped appears when staff release it at the end of the year. Until then the command
says it isn't available. The recap is a snapshot taken at release and only covers the
firm's own accounts. Nothing in it is added to anyone's personal figures.

Once a firm's Wrapped is ready, each member is reminded when they log in, until they open
it or about two weeks after release. Each person is reminded separately: one member
opening it doesn't stop the reminder for the others.

## Staff

| Command | What it does |
|---|---|
| `/business offer <firm> <player>` | Offer someone a job (alias `/business hire`). Expires in 5 minutes. |
| `/business offer rescind <firm> <player>` | Take back an offer you sent. |
| `/business offer accept <firm>` | Accept a job offer made to you. |
| `/business offer reject <firm>` | Decline a job offer. |
| `/business staff list <firm>` | List the firm's employees. |
| `/business staff promote <firm> <player>` | Move an employee up one role. |
| `/business staff demote <firm> <player>` | Move an employee down one role. |
| `/business fire <firm> <player>` | Remove an employee (needs staff.remove). |
| `/business resign <firm>` | Quit a firm you work for. |

```text
/business offer Acme Steve
/business staff promote Acme Steve
```

See the **[Hiring & managing staff guide](/docs/guides/hiring-staff)** for the full
walkthrough.

## Roles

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

See **[Permissions & roles](/docs/concepts/permissions-and-roles)** for the full
breakdown.

| Command | What it does |
|---|---|
| `/business staff role list <firm>` | List the firm's roles and their ranks. |
| `/business staff role create <firm> <role> <order>` | Create a role at rank `<order>` (lower number = more senior). The name and the rank must each be unused by the firm's other roles. |
| `/business staff role rename <firm> <role> <newname>` | Rename a role. |
| `/business staff role delete <firm> <role>` | Delete a role. |
| `/business staff role permission add <firm> <role> <permission>` | Grant a permission to a role. |
| `/business staff role permission remove <firm> <role> <permission>` | Remove a permission from a role. |
| `/business staff role permission list <firm> <role>` | List a role's permissions. |

New hires start at the highest numbered rank. Before using this example on a
new firm, move Employee to rank 7 in Explorer and save. Confirm rank 6 is free.

```text
/business staff role create Acme Treasurer 6
/business staff role permission add Acme Treasurer money.spend
```

Managing roles needs `roles.manage`. Reassign staff before deleting a role.
Use `/firm assign <firm> <player> <role>` with `staff.assign` for direct changes.
Firm members can run `/firm access <firm> <player> <action>` to check a grant.

## Accounts

A firm can hold several accounts. Who can use them comes from firm roles, not from
per-account lists you edit: `money.spend` staff are **members** and `money.authorize` staff are
members and **authorizers**, on every account.

| Command | What it does |
|---|---|
| `/business account alias <firm> <accountId> <alias>` | Set a unique, letters-only shop alias for an account (`account.alias`). Use `A:alias` when creating a shop. |
| `/business account clearalias <firm> <accountId>` | Clear an account’s shop alias (`account.alias`); signs using that alias stop working until updated. |
| `/business account list <firm>` | List the firm's accounts with IDs and shop codes. |
| `/business account create <firm> <name>` | Open a new account. |
| `/business account setdefault <firm> <accountId>` | Choose which account the short money commands use. |
| `/business account archive <firm> <accountId>` | Close an account (history is kept). Any balance moves to the firm's default account. You can't archive the default account or the firm's only account. |
| `/business account balance <firm> <accountId>` | Show one account's balance. |
| `/business account transactions <firm> <accountId> [page]` | One account's history. |
| `/business account members <firm> <accountId>` | List an account's members. |
| `/business account authorizers <firm> <accountId>` | List an account's authorizers. |
| `/business account sync <firm> <accountId>` | Re-sync members/authorizers to match staff roles. Allowed for the proprietor, staff holding `account.create` (granular permissions on), staff with the legacy `ADMIN` role (granular permissions off, as no legacy role holds `account.create`), or staff with `business.admin.sync`. |

> [!NOTE]
> `/business staff list`, `/business account list`, `account members` and
> `account authorizers` answer for any firm, whether or not you belong to it. On the
> website, a firm's roster is shown to its members, and to moderators and administrators.

### Moving money (specific account)

To include a memo, type it after the amount without quotes or fill in the optional
Memo field in the firm's Money menu. The ledger records the transaction description
and memo together, up to 255 characters in total.

| Command | What it does |
|---|---|
| `/business account deposit <firm> <accountId> <amount> [memo]` | Put your money into the account. |
| `/business account withdraw <firm> <accountId> <amount> [memo]` | Take money out (`money.spend` or `money.authorize`). |
| `/business account transfer <firm> <fromAccountId> <toAccountId> <amount> [memo]` | Move money directly between two live accounts of the same firm; requires spending authority on the source. |
| `/business account pay into <firm> <accountId> <amount> [memo]` | Pay your own money into the account. |
| `/business account pay player <firm> <accountId> <player> <amount> [memo]` | Pay a player from the account. |
| `/business account pay business <firm> <accountId> <target> <amount> [memo]` | Pay another firm from the account. |
| `/business account pay government <firm> <accountId> <name> <amount> [memo]` | Pay a government account by name. |
| `/business account pay account <firm> <accountId> <targetId> <amount> [memo]` | Pay an external Treasury account by number. |

```text
/business account create Acme Wages
/business account pay player Acme 42 Steve 1000 Invoice 42
```

> [!NOTE]
> Paying money **into** an account (`pay into`/`deposit`) is open to anyone. **Spending**
> — `withdraw` and any `pay` *out* of the firm — needs the **money.spend** or **money.authorize**
> permission. Role sync adds `money.spend`-role staff to every firm account as members and
> `money.authorize`-role staff as members and authorizers. For payments, authorizer status only
> matters on an account set to require authorization, which firm accounts aren't unless server
> staff change it; in [Realty](/docs/reference/realty#buying-for-a-firm-account-or-group), only
> authorizers can buy, price or sell land for the firm. Account access can't be edited by hand;
> give the player a role with the right permission instead.

See the **[Business accounts guide](/docs/guides/business-accounts)** to put this
together, and **[ChestShops for your firm](/docs/guides/chestshop-business)** to route
shop sales into an account.

## Quick money (default account)

Shorthand that acts on the firm's **default** account, so you don't pass an ID
(`balance` is the exception: it totals every account):

| Command | What it does |
|---|---|
| `/business balance <firm>` | The combined balance of all the firm's accounts. |
| `/business deposit <firm> <amount> [memo]` | Deposit into the default account; an optional memo is recorded on the transaction. |
| `/business withdraw <firm> <amount> [memo]` | Withdraw from the default account. |
| `/business pay into <firm> <amount> [memo]` | Pay your money into the default account. |
| `/business pay player <firm> <player> <amount> [memo]` | Pay a player from the default account. The player must be given by their full name (or UUID); a partial name is refused. |
| `/business pay business <firm> <target> <amount> [memo]` | Pay another firm from the default account. |
| `/business pay government <firm> <name> <amount> [memo]` | Pay a government account by name. |
| `/business pay account <firm> <targetId> <amount> [memo]` | Pay an external Treasury account by number. |
| `/business send <source> <target> <amount> [memo]` | Send money from one of your firms to another, with an optional memo. Run `/business send` with no arguments to list your firms and their balances first. |
| `/business transactions <firm> [page]` | History across all the firm's accounts. |

## Direct debits

See [Direct debits](/docs/guides/direct-debits) for examples and payment timing.
Use `daily`, `weekly` or `monthly` for the period. The ID is the agreement
number shown in chat.

| Customer command | What it does |
|---|---|
| `/business debits` | List your open requests and agreements. |
| `/business debit accept <id>` | Approve the proposed terms. The first recurring payment becomes due immediately. |
| `/business debit reject <id>` | Decline a request. |
| `/business debit revoke <id>` | Stop new charges. Payments already in progress can finish. |
| `/business debit resume <id>` | Restart a suspended recurring payment. |

| Business command | What it does |
|---|---|
| `/business debit propose recurring <firm> <player> <period> <amount> <reference>` | Request a fixed automatic payment each period. |
| `/business debit propose ondemand <firm> <player> <period> <cap> <reference>` | Request permission to charge up to a total per period. |
| `/business debit charge <firm> <id> <amount> [memo]` | Collect an approved on-demand payment. |
| `/business debit list <firm>` | List the firm's open requests and agreements. |
| `/business debit cancel <firm> <id>` | End the agreement for the firm. |

## Ownership transfer

The admin proprietor command ends any employee role held by the incoming or
outgoing owner, preserves employment history, cancels pending ownership transfers,
and records who performed the handover. Other employees retain their roles.
Linked accounts keep their IDs, balances and shop aliases; account ownership and
access are reconciled to the new proprietor and the remaining staff roles. Shops
linked to those accounts stay linked.

If Treasury is unavailable, the command reports that ownership changed but account
access still needs repair. The automatic reconciliation job retries ownership and
permissions from the committed firm state; rerunning the command also retries.
Until repair completes, some accounts may still grant the previous owner access.

When the proprietor changes, through the admin command or a completed transfer, the
firm's business API keys that the previous proprietor issued are revoked in the same
step. The new owner is told how many were revoked when they complete a transfer, and
issues new keys if they need them. Disbanding a firm revokes all of its business API keys.


Handing the firm to someone else is a confirmed, two-sided handshake:

| Command | What it does |
|---|---|
| `/business transfer begin <firm> <player>` | Start a transfer; gives you a code. |
| `/business transfer confirm <firm> <player> <code>` | Confirm it with that code. |
| `/business transfer complete <firm> <player>` | The new owner accepts and takes over. |
| `/business transfer cancel <firm> <player>` | Call off a transfer you started, before or after it is confirmed. You are told if there is no open transfer. |
| `/business transfer reject <firm> <player>` | Decline an incoming transfer, before or after it is confirmed. |

## Tax

| Command | What it does |
|---|---|
| `/business tax info <firm>` | Show the firm's tax status and estimated weekly tax. |
| `/business tax exempt <firm> <on\|off>` | Set or clear tax exemption (admin). Accepts any on/off token — `true`/`false`, `yes`/`no`, `on`/`off`, `1`/`0`, `enable`/`disable`. |

## Sales

Read-only reporting over the firm's ChestShop sales. Viewing is gated to the firm's
**proprietor** or staff with the corresponding sales permission — sales figures are the
firm's books, not public.

| Command | What it does |
|---|---|
| `/business sales <firm> [page]` | List the firm's recent ChestShop sales (paginated). |
| `/business sales summary <firm> [days]` | Aggregate sales report — totals, top items, top customers (default 30 days). |
| `/business sales export <firm> <days>` | Get an Economy Explorer link to the firm's sales report for the last `<days>` days (capped by `sales.max-export-days`). The command and the report require `sales.export` or ownership. Explorer also checks website access. |
| `/business sales toggle <firm>` | Turn real-time sale notifications on/off for the firm (owner or `sales.configure`). Alerts reach the owner and online staff who can read sales (`sales.read` for a single sale, `sales.summary` for a digest). Direct-debit alerts go to those with `finance.read`. |

## Chat

A firm-member chat channel (like Factions' `/f chat`); authorized staff can monitor
it through `admin chatspy`. Requires
CarbonChat; messages route through the firm's channel once selected.

| Command | What it does |
|---|---|
| `/business chat` | Enter your firm's chat channel (joins your only firm). |
| `/business chat <firm>` | Enter a specific firm's chat when you're in several. |
| `/business chat off` | Leave firm chat. |

## Permission nodes

Business uses **two** layers of access:

1. **LuckPerms node** — gates the command itself. **Almost every `business.*` node defaults
   to everyone (`default: true`)** — including `business.use`, which the base `/business`
   command needs. The only exceptions are the staff-override nodes `business.admin.*`
   (disband / rename / attribute / proprietor / reload) and `business.tax.exempt`, which
   default to operator-only. Real authorisation for everyday commands is enforced at the
   in-firm role layer below, so the node only governs whether a player may *attempt* the
   command at all.
2. **In-firm role permission** — for actions on a specific firm, the plugin then checks
   the actor’s [role permission](#roles). The firm **owner
   (proprietor) bypasses this layer entirely**.

So a player needs the LuckPerms node **and** (for firm-specific actions) the right
in-firm role.

| Command(s) | Node | In-firm role |
|---|---|---|
| `/business create` | `business.create` | — |
| `/business disband` | `business.disband` | owner only |
| `/business info` | `business.info` | — |
| `/business wrapped` | `business.wrapped` | owner or current staff of the firm |
| `/business list` · `list <player>` · `list all` | `business.list` · `business.list.other` · `business.list.all` | — |
| `/business balance` · `withdraw` · `pay player` · `pay business` · `pay government` · `pay account` · `send` · `transactions` | `business.finance` | `finance.history` for history, `money.spend` to spend |
| `/business pay` (into a firm) · `deposit` | `business.pay` | — |
| `/business offer` / `hire` · `offer rescind` | `business.staff.offer` · `business.staff.offer.rescind` | `staff.invite`, `staff.rescind` |
| `/business offer accept` · `reject` | `business.staff.offer.accept` · `business.staff.offer.reject` | — (the invitee) |
| `/business fire` | `business.staff.fire` | `staff.remove` |
| `/business resign` | `business.staff.resign` | — |
| `/business staff promote` · `demote` | `business.staff.promote` · `business.staff.demote` | `staff.promote`, `staff.demote` |
| `/firm assign` | `business.staff.promote` | `staff.assign` |
| `/firm access` | `business.staff.role.list` | Firm member or proprietor |
| `/business staff list` | `business.staff.list` | — |
| `/business staff role create` · `rename` · `delete` | `business.staff.role.create` · `.rename` · `.delete` | `roles.manage` |
| `/business staff role permission add` · `remove` | `business.staff.role.permission.add` · `.remove` | `roles.manage` |
| `/business staff role list` · `permission list` | `business.staff.role.list` · `business.staff.role.permission.list` | Firm member or proprietor (`roles.manage` until the Access tab appears) |
| `/business account create` · `setdefault` · `archive` | `business.account.create` · `.setdefault` · `.archive` | `account.create`, `account.default`, `account.archive` |
| `/business account alias` · `clearalias` | `business.account.alias` | `account.alias` |
| `/business account sync` | `business.account.sync` | proprietor; `account.create` with `business.permissions.enabled` on, or the legacy `ADMIN` role with it off; `business.admin.sync` (operator) for any firm |
| `/business account list` · `members` · `authorizers` | `business.account.list` · `.members` · `.authorizers` | — |
| `/business account pay into` | `business.pay` | — |
| `/business account deposit` · `withdraw` · `transfer` · `pay player` · `pay business` · `pay government` · `pay account` · `balance` · `transactions` | `business.account.finance` | `finance.balance` for balances, `finance.history` for history, `money.spend` for deposits and spending |
| `/business transfer begin` · `confirm` · `cancel` | `business.transfer.begin` · `.confirm` · `.cancel` | owner only |
| `/business transfer complete` · `reject` | `business.transfer.complete` · `.reject` | — (the recipient) |
| `/business attribute set hq` · `discord` | `business.attribute.hq` · `business.attribute.discord` | `profile.hq`, `profile.discord` |
| `/business tax info` | `business.tax.info` | — |
| `/business tax exempt` | `business.tax.exempt` | operator action |
| `/business sales` · `sales summary` | `business.sales` | proprietor / `sales.read`, `sales.summary` |
| `/business sales export` | `business.sales.export` | proprietor / `sales.export` |
| `/business sales toggle` | `business.sales.toggle` | owner / `sales.configure` |
| `/business chat` | `business.chat` | firm member |
| `/business admin disband` | `business.admin.disband` | — (operator, bypasses firm roles) |
| `/business admin releasename` | `business.admin.releasename` | — (operator; disbanded firms only) |
| `/business admin rename` | `business.admin.rename` | — (operator, bypasses firm roles) |
| `/business admin set hq` · `set discord` | `business.admin.attribute` | — (operator, bypasses firm roles) |
| `/business admin set proprietor` | `business.admin.proprietor` | — (operator, bypasses firm roles) |
| `/business reload` | `business.admin.reload` | — (operator) |

> [!NOTE]
> The base `/business` command itself needs `business.use`. In `plugin.yml` **almost every
> `business.*` node defaults to everyone (`default: true`)** — including `business.use` —
> so players can run businesses out of the box; only the staff-override nodes
> `business.admin.*` and `business.tax.exempt` default to operator-only. The "owner only"
> rows require the proprietor. The
> `business.admin.*` overrides go the other way: they let operators act on any firm,
> ignoring proprietorship and firm roles entirely.

## Firm menu

Use `/firm menu` to choose an active firm you own or work for. Archived firms are hidden;
hover over a firm to see its ID, owner and headquarters (when set). Use `/firm menu <firm>`
(with a name or numeric ID) to open a firm's overview. The Curator chest dashboard shows
its aggregate balance and opens paginated staff and account lists. Money actions
and the **Manage** button on each list open Usher input dialogs. Staff forms
send employment offers or fire employees; account forms create accounts or change
the default account. Money forms support deposits (`business.pay`), withdrawals and payments to a
player, another firm, or the selected firm from your personal account.

Choose an action, fill its required fields and press **Submit**. Enter ordinary decimal amounts such as `10.50`. Recipient
names/IDs and new account names use one word per field (letters, numbers, `.`, `_` and `-` only), and an invalid entry keeps the form open. **Set default account** is chosen from a list of the firm's accounts. Actions run the existing
commands with current server and firm-role permissions. An open menu does not
retain permissions after they are revoked. Each menu session submits once; reopen
`/firm menu` after an action to see updated data. **Refresh overview** reloads the
selected firm. **Back** in a form reloads the dashboard without submitting; **Close**
dismisses it. List arrows page through firms, staff and accounts. Menu icons are
display controls and cannot be taken into your inventory.
