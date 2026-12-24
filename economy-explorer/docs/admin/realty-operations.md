---
title: Realty operations and upgrades
order: 16
description: Upgrade Realty's separate schema safely, and operate account and firm owners, sale payments, plot access, lease changes, modules and preview services.
---

# Realty operations and upgrades

Realty is a separately versioned submodule, pinned at release 2.7.0. Match the
plugin, modules, REST and property website to the revision pinned by your economy
release. This page, [commands](/docs/reference/realty) and
[configuration](/docs/admin/config-realty) describe 2.7.0.

Before changing a live Realty database, read the
[release notes](https://github.com/MCCitiesNetwork/realty/tree/986d61a03055f11e8cf7d5c559a006257ad8afc3/docs/release-notes)
for every version between the one you run and the pinned one. They are the
authority for each step; this page collects what they require.

## Upgrade to 2.7.0

Realty migrates its own database: the first time a new plugin jar starts, it
applies every outstanding migration in order and commits each one. Economy Flyway
is not involved. `realty-rest` 2.7.0 refuses to start unless the schema is
exactly version 25, so the plugin always goes first.

| Release | Schema after | Upgrade together | Act before you start |
|---|---|---|---|
| 2.1.0, 2.1.1 | 19 (unchanged) | Plugin only | — |
| 2.2.0 | 20 | Plugin, `realty-rest` | Offers are turned off on every freehold that has no offer on it. |
| 2.3.0 | 21 | Plugin, `realty-rest`, PlayerNotifications module | Vault-only servers must set `escrow` in `settings.yml`. Treasury servers must run a Treasury that provides API `2026.11.38.1`, which Realty 2.3.0 to 2.7.0 is built against. |
| 2.4.0 | 24 | Plugin, `realty-rest`, PlayerNotifications module | Back up: V23 and V24 permanently delete leftover rows. |
| 2.5.0 | 24 (unchanged) | Plugin; PlayerNotifications 1.5.0 or later with its module | Grant [extension caps](#extension-caps), or non-operators can give a lease 0 extensions. |
| 2.6.0 | 24 (unchanged) | Plugin | Give every party in `settings.yml` and `fees.yml` a `type`; replace the removed type flags in scripts. |
| 2.7.0 | 25 | Plugin, **every** module jar, `realty-rest`, property website | Check `exempt-account-types`; replace `--group` in scripts; grant `realty.command.auction.cancel.others`. |

> [!WARNING]
> V23 deletes every lease and freehold contract row that no longer belongs to a
> region, and V24 deletes every tag on a region name that is not registered with
> Realty. Neither can be undone, and MariaDB cannot roll back a schema change
> that has run. A backup taken with the game server and `realty-rest` stopped is
> the only way back.

The steps below take a server on 2.0.0 or later to 2.7.0 in one maintenance
window. The release notes describe each release's upgrade from the one before
it; a jump across several releases was not rehearsed for these docs, so rehearse
it on a copy of your data first.

1. **Prepare while the server still runs.**
   - Grant `realty.leasehold.extensions.<n>` or
     `realty.leasehold.extensions.unlimited` to every rank that sets up leases.
   - In `settings.yml` and `fees.yml`, add `type: player` to every party that is
     meant to be a player. An untyped name is now looked up as every type.
   - In `settings.yml`, look for a `type: government` line you did not write on
     a default party. Before 2.6.0 Realty merged the shipped default into a
     party you had written, which could add it. Remove it if the party is not a
     government account.
   - On a Vault-only server, add `escrow: { name: <player> }` to `settings.yml`.
   - Decide `exempt-account-types` in `taxes.yml` before any plot is given to an
     account. See [Realty configuration](/docs/admin/config-realty).
   - Find scripts and command blocks that use `--government`, `--business`,
     `--system` or `--group`, and rewrite them with
     [party prefixes](/docs/reference/realty#naming-a-party).
2. **Stop `realty-rest` and the game server, then back up.** Record versions,
   defaults and account IDs. Back up the Realty database together with Treasury
   and the matching worlds and regions: restoring Realty alone after new payments
   would leave Treasury and property state inconsistent.
3. **Replace the Realty plugin jar and every jar in `plugins/Realty/modules`**
   with their 2.7.0 versions. An old `query-service` module cannot name firms, so
   the REST API would show `bus:#7` instead of `bus:Acme`. If you use the
   PlayerNotifications module, upgrade PlayerNotifications itself to 1.5.0 or
   later first, and remove `chat-adapter.jar` so online players are not notified
   twice.
4. **Start the game server and read the log.** Keep ordinary players out until
   you have verified the result. Expect one line per migration that ran:

   ```text
   Applied migration V20: offers off by default
   Applied migration V21: sale fees
   Applied migration V22: lease delete when vacant
   Applied migration V23: contract region cascade
   Applied migration V24: region tag world
   Applied migration V25: titleholder and buyer parties
   ```

   On Treasury the first start on 2.3.0 or later also logs a line beginning
   `Created the Treasury account 'Realty Holding'`. Read the errors and warnings
   about default parties and levies: a setting that names two parties stops
   resolving, and one that now names something other than a player is reported
   with the party found. If a migration fails, Realty logs
   `Schema migration failed!` and disables itself: stop the server and restore
   the backup.
5. **Start `realty-rest` 2.7.0**, then the property website. `realty-rest`
   stops with a schema-version error if the plugin has not migrated yet.
6. **Review permissions** against [the changes below](#permission-changes-since-200),
   and copy new wording into `messages.yml` from
   `plugins/Realty/defaults/default-messages.yml`. Realty adds missing keys but
   never replaces a key you already have, so help text and several notices keep
   their old wording until you copy them. Each release's notes list the keys.
7. **Exercise the paths that changed** before restoring player admission: a buy
   with and without a fee, an auction and an offer through payment and through an
   expired deadline, a buy with `--as` for a firm, `/realty add bus:<firm>`, a
   property-tax cycle on staging, and the property REST responses.

No plot changes owner in the upgrade, and sales part-way through payment
continue. A payment that began before 2.3.0 finishes under the old rules: its
instalments went straight to the seller, it carries no fees, and nothing is
refunded if its deadline passes.

There is no downgrade. On a newer schema an older plugin jar logs
`Schema migration failed!` with `Database schema version <n> is newer than the
maximum supported version <m>` and disables itself, and V25 drops the columns
that earlier releases read. Going back to an earlier release means restoring
the backup from step 2.

### From a version before 2.0.0

Servers on the old player-UUID model must first complete the 2.0.0 migration.
Require migration V19 (`parties`) to succeed, then follow the reviewed manual
procedure in the
[2.0.0 upgrade notes](https://github.com/MCCitiesNetwork/realty/blob/986d61a03055f11e8cf7d5c559a006257ad8afc3/docs/release-notes/2.0.0.md)
to map legacy government UUIDs to the **verified Treasury government account
IDs**. A wrong but valid government account can silently redirect money and
authority, so verify contract and history destinations before reopening.
Keep players out with the whitelist from the first start until that mapping is
done, as the notes describe: until then a payment a player triggers reaches the
legacy UUID's personal account. Scheduled termination refunds can still run
during this phase; inspect and reconcile any affected payments. The old
`default-*-uuid` settings are ignored:
set the party objects described in
[Realty configuration](/docs/admin/config-realty#naming-a-party-in-settingsyml-and-feesyml).

## Parties: players, accounts and groups

A landlord, a freehold's authority and a freehold's titleholder can each be a
player, a Treasury government, business or system account, or a permission
group mapped to an account. Tenants are always players. Commands name a party
with a prefix; see [Naming a party](/docs/reference/realty#naming-a-party).

Check `/realty group list`, and map a group with
`/realty group map <group> <account>`, naming the account as `gov:Interior`,
`bus:Acme` or `#<id>`. Realty refuses to:

- unmap a group while contracts **or history** name it;
- change a group's account while the group is paying for a bid or an offer, or
  is owed a refund or money from a sale, unless the current account is archived.

Remapping changes the funding and management account: record the old mapping and
verify the new account first.

Accounts must be live, non-personal and not require authorization for every
transfer. `account-managers: members` lets an account's direct members and
authorizers act for it; `authorizers` narrows that. Realty reads only direct
members and authorizers: Treasury LP account-group grants are not seen, so a
government permission working in game does not by itself establish Realty party
access. Group parties need Vault's permission service, and account parties need
Treasury. With the Business plugin, `bus:Acme` names any live firm's default
account; without it, `bus:` finds only the sender's own business accounts, and a
firm cannot be let onto a plot. For a firm, Business makes the proprietor and
staff whose role has `money.authorize` authorizers of every firm account, and
staff whose role has only `money.spend` members. A firm whose roles still use
bundles gets the same result: `ADMIN` includes `money.authorize` and `FINANCIAL`
includes only `money.spend` ([firm roles](/docs/concepts/permissions-and-roles#firm-roles)).
Realty's 2.7.0 release notes describe firms by those bundle names.

Anyone with `realty.command.set.authority` may change any freehold's authority;
there is no `.others` gate for that command. Review that grant carefully.
Create/register permissions allow any resolvable named party. Nobody can buy,
bid on, make an offer for or be agent of a plot whose owner or authority they act
for. `realty.bypass.conflict-of-interest` lifts that for someone who acts for
the owner or authority; the owner or authority itself is still refused.

## Plots held by accounts and firms

The titleholder recorded by Realty decides who runs a freehold, not WorldGuard's
owner list. Realty writes that list itself:

| Titleholder | WorldGuard owners Realty sets |
|---|---|
| A player | That player. |
| An account | Every direct member and authorizer of the account. |
| A permission group | The group, as an owner group. |

What those people may do through Realty depends on their role in the account.
Members can build, change who may build, create subregions, cancel an auction,
turn offers on or off and reject offers (authorizers only, with
`account-managers: authorizers`). Setting or clearing a price, accepting an
offer, starting an auction, transferring the plot, appointing agents and setting
fees take an authorizer. Spending the account's money with `--as` takes an
authorizer, and no staff permission replaces that.

For a plot a group holds, the players Vault places in the group take the
members' part whatever `account-managers` says, and the authorizers of the
group's account take the authorizers' part.

An account or group takes a title only from one of its own authorizers:
`/realty transfer` and `/realty set titleholder` refuse anyone else, unless they
hold the command's `.others` node. A plain member can therefore neither load a
firm with land it must pay tax on nor move their own land into an account that
pays none.

While a freehold has no titleholder, the managers of its authority run it. A
player added by hand as its WorldGuard owner can still manage who builds there,
its subregions and its preview, but cannot transfer it.

`/realty add` can also let in a whole firm (`bus:Acme`), one of its roles
(`bus:Acme/Architect`), a government account (`gov:Interior`) or a permission
group (`grp:builders`). Entries for firms and government accounts need a region
registered with Realty.

Realty brings a plot's owners and these entries into step with Treasury and
Business every `plot-access-sync-seconds` (300 as shipped). Neither plugin announces a change,
so someone who is fired can keep building until the next run. `/realty sync`
(`realty.command.sync`) runs it at once and replies with the number of plots
checked and changed, then one line per problem. Where an account's or firm's
people could not be read, nobody is added or removed.

Know these limits before relying on it:

- **A member can still take money out of an account through Treasury itself.**
  The authorizer rule covers only what is done through Realty.
- **An entry for a closed firm or an archived account lets nobody in.** A firm
  role renamed in Business loses its access until it is added under the new name.
- **WorldGuard's `/rg info` still lists the people on a plot**, including a
  firm's staff, to anyone who may use it. Whoever manages a plot can also learn
  who works for a firm by adding the firm to the plot.
- **An authorizer who leaves can leave an agent behind.** The agent stays until
  `/realty agent remove` or the next change of title.
- **After a crash, a plot can keep its last owner's people in WorldGuard**,
  because WorldGuard saves regions every 30 seconds. The next `/realty sync`
  corrects plots held by accounts and groups. For a plot a player holds, check
  `/rg info` and use `/rg removeowner` and `/rg removemember`.

When a firm is disbanded, its plots, leases, fees and refunds pass to its
proprietor as a player at the next sync. Prices, tenants and people added by
name stay. The firm's agents end, and its bids and offers are withdrawn and
refunded to the proprietor. Closing one account of a firm that stays open also
passes that account's plots to the proprietor, who can transfer them back.

## Sale payments and the holding account

`/realty buy` pays the seller and each fee recipient directly. Auction and offer
instalments instead wait in a **holding account** until the buyer has paid in
full. Realty then pays the seller the price minus seller-paid fees, and pays
each fee to its recipient. If the payment deadline passes first, the holding
account refunds the buyer.

On Treasury the holding account is a `SYSTEM` account named `Realty Holding`,
which Realty creates on first start and keeps free of overdraft. On a Vault-only
server it is the `escrow` player's account.

While the holding account cannot be used — it is archived, or no escrow player
is set — Realty refuses instalments, does not move auctions to payment or accept
offers, and pauses payment deadlines so no buyer expires because of it. The log
shows one `SEVERE` line when it stops working and one notice when it recovers:

```text
Realty's holding account cannot be used: <reason>. Until it is fixed, payment deadlines are paused, buyers cannot pay, auctions do not move to payment and offers cannot be accepted.
Realty's holding account can be used again; payment deadlines run again from where they were paused.
```

Once a buyer has paid in full, the title is theirs even if a payout fails. A
failed payout or refund is tried again once an hour, 24 times in all, so about
a day passes before Realty gives up on it. The release notes say every
scheduler run; the code waits 60 minutes between attempts. Realty logs the
cases that need staff at `SEVERE`; each record stays in the database:

| Log line contains | What happened | What to do |
|---|---|---|
| `failed for the 24th time … and will not be tried again. Pay it by hand from the holding account.` | A sale payout or refund failed 24 times. | Fix the cause named in the line, then pay it from the holding account. |
| `These sale payments were being paid when Realty last stopped` | Payouts or refunds were mid-payment when the server stopped. They are listed at the next start and are not retried. | Check each against the Treasury ledger before paying anything. |
| `was interrupted; check whether it was paid` | A payout or refund hit an unexpected error while being paid. | Check it against the ledger. |
| `was paid, but recording it failed` | The money moved, but Realty could not record it. The record stays claimed and is not paid again. | Mark it paid by hand. |
| `has been pending since … its transfer may or may not have gone through` | An instalment has been pending for more than 10 minutes, as after a crash mid-payment. Its deadline is suspended. | Check the ledger, then follow the line's instruction for `FreeholdContractBidPayment` or `FreeholdContractOfferPayment`. |

On Vault, changing the escrow player while sales hold money logs a warning, and
the money stays with the old escrow player until you move it.

In Treasury, bid instalments and an auction seller's payout carry
`plugin_system=realty-auction`. Fee payouts, refunds and every other Realty
payment carry `realty`. Payout memos read `Sale payout (<source>): <region>` and
refund memos `Sale refund (<reason>): <region>`, where the reason is one of
`bid-expired`, `offer-expired`, `auction-cancelled`, `region-deleted`,
`firm-closed` or `sale-ended`.

`/realty transfer` and `/realty set titleholder` are refused while a buyer is
paying for a plot. Fees and levies are configured in
[`fees.yml`](/docs/admin/config-realty#sale-fees-and-levies-feesyml); no fee is
charged until a levy is enabled or a player attaches one.

## Permission changes since 2.0.0

| Release | Change |
|---|---|
| 2.2.0 | `realty.command.offer.toggle` now defaults to everyone, because a titleholder needs it to turn offers on. `realty.command.offer.toggle.bypass` stays operators-only. A server that set the node in its permissions plugin keeps its own setting. |
| 2.3.0 | New, default everyone: `realty.command.fee.set` · `.remove` · `.list` · `.approve` · `.reject`; `realty.command.levy.set` · `.clear` · `.list`. New, operators only: `realty.command.levy.bypass`. |
| 2.4.0 | New, operators only: `realty.command.subregion.delete` (+ `.others`), `realty.command.subregion.redefine` (+ `.others`), `realty.command.rename` (+ `.others`), `realty.command.redefine`. A server that gives landlords the subregion wand will usually grant the first three with it. |
| 2.5.0 | New: `realty.leasehold.extensions.unlimited` (operators only) and `realty.leasehold.extensions.<n>` (not declared; grant it in your permissions plugin). |
| 2.7.0 | New, operators only: `realty.command.sync` and `realty.command.auction.cancel.others`. `realty.command.auction.cancel` now covers only auctions on plots the player runs. |

`set price`, `set duration`, `set maxextensions` and `unset price` default to
everyone, with the holder check enforced by Realty. Remove stale
`modify.price|duration|maxextensions` and `.leasehold` grants or denials from
before 2.0.0, replacing them with the corresponding `set` nodes where needed.
The [command reference](/docs/reference/realty#permission-nodes) lists every
node with its shipped default.

### Extension caps

A player's permissions limit how many extensions they may give a lease:

| Permission | Effect |
|---|---|
| `realty.leasehold.extensions.unlimited` | Any number, including unlimited. Operators have it by default. |
| `realty.leasehold.extensions.<n>` | At most `n`. A player with several gets the highest. |
| Neither | 0: the lease runs for one period and cannot be extended. |

A wildcard such as `realty.*` grants `.unlimited`; a negated node does not
count. The cap applies to `/realty create leasehold`, `/realty register
leasehold`, the subregion dialog, `/realty set maxextensions` and
`/realty modify accept`. It never applies to the console, to a player using
`realty.command.set.maxextensions.others` or `realty.command.modify.others`, or
to a change that does not raise a lease's limit.

The cap belongs to the player acting, not the landlord: two managers of one
account can give different limits on the same land. Existing leases keep their
limits. A tenant's request is not capped when it is made, so a landlord can
receive a request they cannot accept; it stays pending until rejected or
withdrawn.

## Lease changes

A landlord's occupied-lease term change waits until renewal; a tenant's request
needs landlord acceptance. `.others` bypasses holdership only. Immediate changes
require `--now` and `realty.command.set.now`; holder changes on occupied leases,
unlimited extensions and changes during termination need that path. Inspect
pending proposals and the next-renewal result, not just the command response.
`/realty modify accept` and `reject` act only on a proposal that is still
waiting: if the tenant replaced it, run the command again on the new one. From
the console, a term change on a rented lease can be scheduled only when the
landlord is a player; for any other landlord add `--now`.

For termination, record notice date, any extension charge and expected refund.
`terminate --now` has its own permission and ends immediately; ordinary
termination honors the configured notice. `rentable false` blocks new rentals
without evicting the current tenant. Verify refunds and property state separately.

When a lease ends or its landlord changes, Realty removes the region's
WorldGuard owners **and members**, so a vacant leasehold has neither. Regions
whose lease ended before 2.5.0 were not cleaned up: a former tenant can still be
a member of one until it is rented again or staff remove them with
`/realty remove`.

## Renaming, reshaping and deleting regions

Use Realty's commands rather than WorldGuard's, which skip Realty's rules:

- **`/realty rename <region> <name>`** keeps contracts, signs, tags and history.
  The new name may contain only letters, digits and hyphens, is stored in lower
  case and must not be in use in that world. Only cuboid and polygon regions can
  be renamed.
  Web links to the old name return 404, because `realty-rest` and the property
  website address a region by name. The flag profile is applied again, which
  removes flags set by hand. A grouped profile in `profiles.yml` that lists the
  old name stops applying, and the reply warns you. If the new name belonged to
  a region deleted earlier, that region's history appears under it.
- **`/realty redefine <region>`** reshapes any registered region to a WorldEdit
  selection with no confirmation step. Subregions must stay inside the new
  shape. The region's captured preview is deleted; capture it again.
  `/rg redefine` still works and still skips these checks.
- **`/realty subregion delete <region>`** is the landlord's route. A rented
  subregion is deleted by the scheduler within a minute of the tenant leaving.
  A standalone leasehold, and anything from the console, uses `/realty delete`.

Rename and redefine are refused while a preview of the region is being captured.
Realty runs operations on one region one at a time. An operation queued behind a
rename of the same region reports the region as not registered: run it again
under the new name. If the scheduler cannot read the current name of a region
whose lease has ended, it settles the lease and pays any refund but leaves
WorldGuard alone; the log names the former tenant, who must be removed from the
region by hand.

## Modules, REST and preview operations

Use `/realty module list` and `/realty module reload <module>` with compatible
jars. Since 2.5.0 the PlayerNotifications module stores each notification in the
player's inbox and sends it at once; a delivery that fails is logged as a
warning. Without any delivery module, Realty's notifications reach nobody and
startup logs a warning.

Verify the query-service and REST contracts together:

- Party fields have `kind`, `id` and `name`. An owner, buyer or bidder can be
  any kind of party: read `kind` before parsing `id`, because only a player's
  `id` is a UUID.
- Party regions are at `GET /v1/parties/{kind}/{id}/regions`, which fills
  `owned` for accounts and groups. The `authority` listing category is separate
  from leasehold `landlord`; a stale client interpreting the old category can
  show the wrong land without an error.
- `GET /v1/region/members` has an `access` list of the firms, roles and accounts
  let in, such as `bus:Acme/Architect`. It never names an account's people: the
  owners' `players` is empty when an account holds the plot, and people let in
  through an entry are left out. For a minute after a plot changes hands both
  `players` lists are empty.

The separate [Realty REST guide](https://github.com/MCCitiesNetwork/realty/blob/986d61a03055f11e8cf7d5c559a006257ad8afc3/realty-web/realty-rest/README.md)
and [property web guide](https://github.com/MCCitiesNetwork/realty/blob/986d61a03055f11e8cf7d5c559a006257ad8afc3/realty-web/README.md)
cover service-specific configuration; these are not Economy Explorer routes.

Preview capture is player-only. As well as `realty.command.schematic.capture`,
the player must be a member of the plot or one of the people who run it, or hold
`realty.command.schematic.capture.others`. A cooldown and a volume limit apply.
Set the blocks-per-tick budget for the server; `--force` bypasses cooldown
only. Verify the preview after capture and inspect DB size/packet errors on failure.
The stored hollow exterior format has no restore command and is not WorldEdit
compatible. Keep actual world backups independently.
