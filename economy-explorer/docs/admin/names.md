---
title: Shared names
order: 17
description: The Admin Names page, which lists names held by more than one player, firm or government account, and what each recommended fix means.
---

# Shared names

Players, firms and government accounts share **one namespace**: no two of them may
hold the same name. Open **Admin → Names** to see every name that is currently held
more than once, with the recommended fix for each. The page needs both
`firm.admin.read` and `account.admin.read`, and every view is recorded in the audit log.

> [!NOTE]
> The page is read-only. Fixes cannot be applied from it yet, so each recommendation
> is a suggestion for staff to carry out with the existing firm and account tools.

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
| Link player to account | A government account's owner is the same-named player | Link the player to the government account and retire the player entry. |
| Staff review | A real player has arrived with a government account's name, or two government accounts share a name | Staff decide. |

The suggested new name is `<name>-Firm`. If that breaks the firm name rules (2 to 32
letters, digits, spaces, underscores, full stops and hyphens, not starting with a
digit) or is already held by a player, a firm or a government account, the page
suggests `<name>-Firm-<firm number>` instead. If that breaks the rules or is taken too,
no name is suggested and staff must choose one.
