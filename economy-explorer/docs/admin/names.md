---
title: Shared names
order: 17
description: The Admin Names page, which lists names held by more than one player, firm or government account, and how to fix them by renaming firms, releasing the names of disbanded firms, or linking a player to a government account and retiring the player's name.
---

# Shared names

Players, firms and government accounts share **one namespace**: no two of them may
hold the same name. Open **Admin → Names** to see every name that is currently held
more than once, with the recommended fix for each. The page needs both
`firm.admin.read` and `account.admin.read`, and every view is recorded in the audit log.

Staff with the right permissions can fix the firm side of a clash from the page
itself: rename an active firm or release a disbanded firm's name, one row at a time
or for every row in the filtered list. A government account that shares a name with a
player is fixed in two steps, the second of which is on this page: see
[Government accounts and players](#government-accounts-and-players). Settling
government clashes cannot be done from the page yet.

## The rule

- **Players keep their name.** A firm that shares a name with a player, even its own
  proprietor, has to change.
- A firm that shares a name with a **government account** also has to change.
- Names compare the way the database does, so capital letters do not matter:
  `Acme` and `ACME` are the same name.
- Government accounts that clash with a same-named player are leftovers from before
  Treasury. They are linked to the government account and the player entry is retired.

What counts as holding a name:

- **A player:** their current in-game name. Placeholder entries, created before a
  player's name was known, do not count.
- **A firm:** its name, while the name is reserved. A disbanded firm keeps its name
  reserved until it is released.
- **A government account:** its display name, archived accounts included.

Personal, business and system account labels and shop aliases are not part of the
namespace and are never listed.

## Reading the list

Each row is one **pair** of parties. A name held by a player, a firm and a government
account appears as three rows, one for each pair.

| Clash | Meaning |
|---|---|
| Firm and player | A firm's reserved name matches a player's name |
| Government and firm | A government account's name matches a firm's reserved name |
| Government and player | A government account's name matches a player's name |
| Duplicate government | Two government accounts share a name |

For firms the page also shows the proprietor, when the firm was created, how many live
accounts are linked to it and how many shops it has active. An **Owns the firm** tag on
the player means the firm's proprietor is the player it clashes with. For government
and player rows, **Already linked** means the player's identity already redirects to
that account.

Each query shows at most 1,000 rows. If one reaches that limit the page says so, and
there may be more clashes than are listed.

Use the filters to narrow the list by clash, recommended action, firm state (active or
disbanded) or same owner, search by name, and sort by name, clash or action. The quick
filters **To rename**, **To release** and **Government** cover the common cases. The
export menu downloads the filtered list as CSV, with ids and UUIDs.

## Recommended actions

| Action | When | What it means |
|---|---|---|
| Rename firm | An active firm clashes with a player or government account | Rename the firm to the suggested name, `<name>-Firm`. |
| Release name | A disbanded firm still reserves a clashing name | Release the firm's reserved name. |
| Link player to account | A government account's owner is the same-named player | Link the player to the government account, then retire the player's name. |
| Staff review | A real player has arrived with a government account's name, or two government accounts share a name | Staff decide. |

The suggested new name is `<name>-Firm`. If that breaks the firm name rules (2 to 32
letters, digits, spaces, underscores, full stops and hyphens, not starting with a
digit) or is already held by a player, a firm or a government account, the page
suggests `<name>-Firm-<firm number>` instead. If that breaks the rules or is taken too,
no name is suggested and staff must choose one.

## Fixing clashes

What you can fix here, and the permission each needs (on top of the two read
permissions the page itself needs):

| Row's recommended action | Control | Permission |
|---|---|---|
| Rename firm | **Rename** | `firm.rename` |
| Release name | **Release** | `firm.name.release` |
| Link player to account, not linked yet | **Add a redirect**, a link to [Admin → Account redirects](/docs/admin/account-redirects) | `account_redirects.read` to see the link |
| Link player to account, already linked | **Retire player name** | `account_redirects.manage` |
| Staff review | none | |

Every fix works the same way: a **dry run** shows what would change and what would
be skipped, you **type a confirmation**, and only then does anything happen. The
controls are disabled, with the reason beside them, if you lack the permission or if
this Explorer has no Treasury admin API configured.

### Fix one clash

1. Find the row and press **Rename** or **Release** in its Fix column.
2. The dialog runs the dry run straight away.
   - For a rename, the new name starts as the suggestion. You can type another name
     and press **Check name** to dry-run that one instead.
3. Read what will change. A firm that cannot be fixed is listed under *will be
   skipped* with the reason, and the confirmation stays locked.
4. Retype the firm's exact current name to confirm, then press the button.
5. The dialog shows the result. The list behind it has already refreshed, and the
   fixed row is gone.

### Fix many clashes

**Fix the rows in this list** sits above the table. **Rename N firms** and **Release N
names** act on every firm in the table as it is filtered now (search, filters and
sort), so use the quick filters **To rename** and **To release**, or your own, to
choose what is included. N counts firms, not rows: a firm that clashes with both a
player and a government account is one firm.

1. Press **Rename N firms** or **Release N names**.
2. Read the dry run: the firms that will change, the firms that will be skipped and
   why.
3. Type the phrase shown, such as `RENAME 102 FIRMS` or `RELEASE 59 NAMES`. The number
   is the number of firms that will change, not the number that matched.
4. Press the button. The firms are changed one at a time. A failure on one firm does
   not stop the others. The dialog stays open until every firm has been tried.
5. The result lists how many were applied, failed, changed since the preview or were
   not attempted, and each failure with the Treasury API's message, HTTP status and
   error code. The list behind the dialog has already refreshed.

A single request changes at most **200 firms**. If more match, the dry run says so and
includes the first 200; apply, then open the control again for the rest.

### What the dry run skips, and why

Nothing is skipped silently. Each skipped firm says what to do next.

| Reason | What it means | What to do |
|---|---|---|
| No free name fits | Neither `<name>-Firm` nor `<name>-Firm-<number>` is valid and free | Open the firm's row and type a name |
| No longer clashes | Someone fixed it since the list loaded | Nothing |
| Firm state changed | An active firm was disbanded since (or the reverse), so the other fix applies | Use the other control |
| Still has live accounts | A disbanded firm still has accounts linked, and its name cannot be released | Open the firm's page and sort out its accounts, then release the name |
| Not a valid firm name | A typed name breaks the firm name rules | Type another |
| Name already held | A typed name belongs to a player, a firm (`firm #12`) or a government account (`government account #5`) | Type another |
| Same name as another firm in this change | Two firms were given the same new name | Type another |

The dry run changes nothing. When you apply, the Explorer plans again from the
current data, and applies a firm only if its plan still matches what you previewed.
Anything that changed in between, such as a name taken in the meantime, is reported as
*changed since the preview* and left alone. The Treasury API checks again as well.

### What a rename also renames

When the Business plugin creates a firm's first account it labels it
`<firm name> Corporate Account`. The old name can still find the firm through that
label, so a rename from this page renames the label too, in the same step as the
firm. Only accounts that are linked to the firm and labelled exactly
`<old name> Corporate Account` or `<old name> Corporate Account (<firm number>)` are
renamed, keeping the form they had; an account you labelled yourself is never touched.

If the Treasury API behind this Explorer is older than the page, it renames the firm
but not the label. The page notices on the first firm and stops: the result says that
firm *was renamed, but its corporate account label was not*, and lists the rest as
*not attempted*. Rename that one label from the account's page, update the API, then
run the fix again for the remaining firms.

### Government accounts and players

A government account that shares its name with the player who owns it is a leftover
from before Treasury: the player's Minecraft account stood in for the government. It
is fixed in two steps.

1. **Link.** A row that reads **Not linked yet** has an **Add a redirect** link in its
   **Fix** column. It opens [Admin → Account redirects](/docs/admin/account-redirects),
   which lists the same player under *Name clashes without a redirect*. Decide there who
   controls the Minecraft account before you add a redirect. Once it exists the row
   reads **Already linked**.
2. **Retire the player name.** A linked row has a **Retire player name** button. It
   opens a dialog that says what will happen. Type the name to confirm and press
   **Retire name**. The dialog closes and the row leaves the list.

Retiring the name takes it away from the player, so only the government account holds
it. It is the same state as a player whose name is not known yet.

What it does not do:

- It deletes nothing. The player's record, wallet, memberships and history are kept,
  and no money moves.
- It does not touch the redirect. Payments other plugins make to that Minecraft
  account's UUID keep going to the government account.
- It does not stop the player coming back yet. If that Minecraft account joins the
  server again, it takes the name back and the row returns. That stops once the name
  namespace is enforced, which needs a later Treasury release. Until then, check this
  page after a player of that name has joined.

The button needs `account_redirects.manage`. Without it the cell says so. It is
also unavailable when this Explorer has no Treasury admin API configured, or when the
API is older than the page; the dialog says so and nothing is changed. The API checks
again when you confirm: if the redirect or the player's name changed since the page
loaded, or the name is no longer the government account's name, it refuses and tells
you what to refresh.

### The audit log

Every firm that is changed gets its own audit entry, the same as renaming or
releasing from the firm's page (`firm.rename` or `firm.name.release`), with the
firm's name before and after. Retiring a player's name is recorded as
`player.name.retire` ("Player name: retire"), with the name and the government account
before and after. Previews are not recorded as changes.

### What you cannot fix here yet

- **Staff review** rows (a real player who arrived with a government account's name,
  and duplicate government accounts). These need a person to decide.
