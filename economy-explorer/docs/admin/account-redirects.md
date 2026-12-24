---
title: Account redirects
order: 23
description: Send a legacy government player's Vault payments to its government account, and control who can spend through one.
---

# Account redirects

Open **Admin → Account redirects** to see and change which Minecraft accounts
are redirected. A redirect makes Treasury use a government account whenever a
plugin pays or charges that Minecraft account through Vault, instead of the
account's personal wallet. It exists for the "players" that government
departments used before Treasury. Older plugins still pay those names and UUIDs.

> [!CAUTION]
> Whoever controls a redirected Minecraft account can spend from its government
> account through any plugin that pays with Vault, such as shops and pay
> commands. Add a redirect only for a Minecraft account the government controls.

## Permissions

| Permission | Allows |
|---|---|
| `account_redirects.read` | Open the tool and read both tables. |
| `account_redirects.manage` | Add, change and remove redirects. Also retire the player name of a linked player on [Admin → Names](/docs/admin/names). |
| `account.read.all` | See the balance of each personal wallet. Without it the tool shows the wallet's number only. |

Give out `account_redirects.manage` as carefully as `account.transfer`: it decides
who can spend government money. Only the admin role has these permissions at
first. See [roles](/docs/admin/roles) to grant them.

Changes go through the [Treasury admin API](/docs/admin/config-services). Where it
is not configured, the tool says so and is read-only.

## What a redirect changes

| Caller | Effect of a redirect |
|---|---|
| A plugin that uses Vault | Balance checks, deposits and withdrawals for that Minecraft account use the government account. Treasury takes no source income tax from a redirected deposit. |
| Treasury's own commands, the REST API, and plugins that name accounts directly, such as Realty | None. They use the account they name, so they can still pay or charge the personal wallet. |

The Minecraft account keeps its personal wallet and the money in it. See
[money left in personal wallets](#money-left-in-personal-wallets).

## Name clashes without a redirect

This table appears when a player's current name is also the name of an active
government account and the player has no redirect. Treasury refuses Vault
payments for these players: their balance reads as zero, and deposits and
withdrawals fail.

A matching name does not prove who controls the Minecraft account. Decide that
first:

- **The government controls it.** Select **Add redirect**. The government account
  with the same name is preselected. Check it is the right one, then follow
  [the steps below](#add-a-redirect) from step 4.
- **A player controls it.** Do not add a redirect. The clash ends when either
  name changes: rename the government account in
  [Admin → Accounts](/docs/admin/explorer-administration#account-changes), or the
  player changes their Minecraft name.

## Add a redirect

1. Select **New redirect**.
2. Enter the player's name or UUID. Use the UUID when the account has no name on
   record.
3. Choose the government account. The list has active government accounts only.
4. Write a note that says why the redirect exists.
5. Select **Review**. Check each fact before you continue:
   - the Minecraft account's name, UUID and last visit. **Never seen** means no
     player with that UUID has joined this economy. Check it is the UUID the
     plugin pays;
   - the government account that Vault will use;
   - the personal wallet that Vault stops using.
6. Select **Create redirect**.

The redirect appears in the **Redirects** table. Then check, in game, that a
plugin that uses Vault shows the government account's balance for that player.
See [when changes take effect](#when-changes-take-effect).

The tool refuses a second redirect for the same Minecraft account. Change the
existing one instead.

## Change or remove a redirect

Select **Edit** to choose another government account or change the note. Review
the old and new account, then select **Save changes**.

Select **Remove** to delete a redirect. The confirmation says what Vault does for
that Minecraft account afterwards:

| Situation | After removal |
|---|---|
| The player's name is also the name of an active government account | Treasury refuses the player's Vault payments until one of the names changes. |
| The Minecraft account has a personal wallet | Vault payments use that wallet again. |
| The Minecraft account has no personal wallet | Treasury opens one the next time a plugin pays the account through Vault. |

If someone else changed the redirect while your page was open, the save is
refused. Refresh the page and review the current redirect before you try again.

### Archived government accounts

A redirect keeps working after its government account is archived. Treasury does
not refuse payments to an archived account, so Vault payments still reach it. The
table marks such a redirect **Archived**. Point it at an active account or remove
it. You can still edit its note.

## Money left in personal wallets

The **Personal wallet** column shows the wallet each redirected account still
has. Vault no longer uses that wallet. Plugins that name accounts directly can
still pay or charge it, so it can hold government money.

This tool does not move money. To move it, first establish what each amount is,
then make a documented transfer in
[Admin → Accounts](/docs/admin/explorer-administration#account-changes). The
repository's `wiki/account-resolution-audit.md` describes that review. Do not
sweep a whole wallet on the strength of its name.

## When changes take effect

Game servers reload redirects every 30 seconds. A server that runs a Treasury
build without this reload reads redirects only when it starts, so it applies a
change at its next restart.

The tables show the stored redirects. They do not show whether each running
server has loaded them.

## Audit

Every change is written to the [audit log](/docs/admin/explorer-administration#audit-evidence)
as **Account redirect: add**, **Account redirect: change** or
**Account redirect: remove**. The target type is **Account redirect** and the
target id is the Minecraft UUID. **Details** shows the government account and note
before and after the change.
