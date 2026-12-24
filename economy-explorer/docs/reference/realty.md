---
title: Realty
order: 4
description: Every /realty command — buying, renting, offers, auctions, sale fees, and managing plots for yourself, a firm or a government.
---

# Realty

**Realty** handles land — buying, renting, auctioning, and managing plots. It's an
open-source plugin created by **md5sha256**, run on our servers and wired into the
economy: purchases and rent move real money through
[Treasury](/docs/reference/treasury), including property tax.

The commands below cover everything from finding a plot to managing one you own. The
base command is `/realty`.

> [!NOTE]
> Most commands act on the plot you're **standing in**. Where a command lists an
> optional `[region]`, you can name a specific plot instead of using your location.
> Where a command takes a `<party>`, you can name a player, a firm, a government
> account or a permission group: see [Naming a party](#naming-a-party).

## Looking around

| Command | What it does |
|---|---|
| `/realty info [region]` | Show a plot's type, owner, price, the fees a sale would carry, and who is let in. |
| `/realty list [owned\|authority\|landlord\|rented] [name] [--page <n>]` | List your plots, or the plots of the [party](#naming-a-party) you name. `owned` and `authority` are freeholds; `landlord` and `rented` are leases. |
| `/realty me [--page <n>]` | List all the plots you own or rent. |
| `/realty search` | Open the search dialog to browse available plots (filter by price, tags, type, occupancy). |
| `/realty history [region]` | Show a plot's transaction history (filter with `--player`, `--event`, `--time`; paginate with `--page`). |
| `/realty help [category]` | Show in-game help. The categories are `discovery`, `tenancy`, `ownership` and `negotiation`, plus `administration` for staff. |
| `/realty version` | Show the plugin version. |

## Getting a plot

| Command | What it does |
|---|---|
| `/realty buy [region] [--as <party>]` | Buy a plot outright at its sale price. |
| `/realty rent [region]` | Rent a plot for its set period. |
| `/realty extend [region]` | Extend your rental before it expires. |
| `/realty unrent [region]` | End **your own** rental early and get a prorated refund. |

```text
/realty info
/realty buy
```

When a sale carries [fees](#sale-fees), `/realty buy` first shows the price, each
fee and the total, with a link that confirms the purchase at that total. The link
runs the command again with `--confirm <total>`. If the total changes before you
confirm, nothing is bought and you're shown the new total.

Add `--as` to pay from an account you're an authorizer of and give it the plot:
see [Buying for a firm, account or group](#buying-for-a-firm-account-or-group).
Rentals are always in your own name.

> [!WARNING]
> When a rental expires you lose access and the plot returns to the landlord. Use
> `/realty extend` in good time.

## Offers

Propose your own price for a freehold. A plot takes offers only after its owner,
or the owner's agent, turns them on with `/realty offer toggle true`. Until then
you're told the plot isn't taking offers.

| Command | What it does |
|---|---|
| `/realty offer send <price> [region] [--as <party>]` | Offer to buy a plot at your price. |
| `/realty offer pay <amount> [region] [--as <party>]` | Pay toward an offer of yours that was accepted. |
| `/realty offer withdraw [region] [--as <party>]` | Take back an offer. |
| `/realty offer outbox` | List the offers you've made, including those of every party you manage. |
| `/realty offer inbox` | List the offers made on your plots, including plots of every party you manage. |
| `/realty offer accept <offerer> [region]` | Accept an offer on your plot. |
| `/realty offer reject <offerer> [region]` | Reject one offer. |
| `/realty offer rejectall [region]` | Reject every outstanding offer on your plot. |
| `/realty offer toggle <true\|false> [region]` | Turn offers on or off for your plot. |

```text
/realty offer send 50000
/realty offer pay 50000
```

`<offerer>` is whoever made the offer: a player's name, or a firm, account or
group with its prefix, such as `bus:Acme`. A name without a prefix only ever means
a player here. Tab completion suggests account offerers by number, such as
`bus:#7`, because one firm can make offers from two accounts.

After an offer is accepted, the buyer pays in one or more instalments before the
payment deadline. A payment after the deadline is refused.

Offers and auctions exclude each other. An offer can't be made or accepted while
the plot is being auctioned, and an auction can't start while the plot has offers.

## Auctions

| Command | What it does |
|---|---|
| `/realty auction info [region]` | Show an auction's bids and deadline. |
| `/realty auction bid <amount> [region] [--as <party>]` | Place a bid. |
| `/realty auction paybid <amount> [region] [--as <party>]` | Pay toward your winning bid. |
| `/realty auction <bidDuration> <paymentDuration> <minBid> <minBidStep> [region]` | Start an auction on a plot you may sell. |
| `/realty auction cancel [region]` | Cancel an auction on a plot you run. |

Times use a short format like `30m`, `1h`, or `2d`.

```text
/realty auction info
/realty auction bid 12000
```

Bids are refused once bidding has closed. If the winner misses the payment
deadline, the plot passes to the next bidder down, skipping anyone who has
already had a turn.

Instalments for an auction or an accepted offer wait in a holding account until
the sale finishes. If the deadline passes first, everything the buyer paid is
refunded to the account that paid it.

## Sale fees

A freehold sale can carry **fees**: a percentage of the sale price paid to someone
other than the seller. A fee is paid either by the buyer, on top of the price, or by
the seller, out of the price. Fees apply to `/realty buy`, offers and auctions, and
every fee is shown before you buy, bid or make an offer.

| Command | What it does |
|---|---|
| `/realty fee list [region]` | List every fee on a plot. `/realty info` shows them too. |
| `/realty fee set <percent> <buyer\|seller> [region] [--authority]` | Attach a fee of up to 100% to a plot, paid by the buyer or the seller. |
| `/realty fee remove [region] [--authority]` | Remove the fee you set, or with `--authority` the authority's fee. |
| `/realty fee approve <recipient> [region]` | As the seller, approve a seller-paid fee someone else set. |
| `/realty fee reject <recipient> [region]` | As the seller, reject it. |
| `/realty levy list` | List the server's levies and their rates. |
| `/realty levy set <levy> [region] --authority [--all]` | Choose the levy for a plot, or with `--all` for every plot of its authority. |
| `/realty levy clear [region] --authority [--all]` | Undo that choice. |

Who the fee is paid to depends on who sets it:

- With `--authority`, a manager of the plot's authority sets a fee paid to the
  authority.
- Without it, the plot's owner sets a fee paid to the owner. For a plot an
  account holds, that takes one of its authorizers.
- An [agent](#agents-sanctioned-auctioneers) sets a fee paid to themselves. It is
  paid only on a sale that agent ran.

Each recipient has one fee per plot; setting it again replaces it. A seller-paid
fee set by someone other than the seller waits for the seller's `fee approve`.
A buyer-paid fee needs no approval.

A **levy** is a fee the server defines, with rates that can rise with the number
of plots the buyer already holds. Each plot pays at most one levy: its own choice,
else its authority's choice, else the server's default levy. Only a manager of the
plot's authority can choose one, and `--authority` is required.

Fees are fixed when a sale locks: at a buy, when bidding ends, when an auction
passes to the next bidder, or when an offer is accepted. While an auction runs
or an offer is open, nobody can add or raise a buyer-paid fee on the plot or
change its levy.

## Managing your plot

| Command | What it does |
|---|---|
| `/realty set price <value> [region]` | Set the sale price of a freehold, or the rent of a lease. |
| `/realty set duration <value> [region]` | Set the rental period. |
| `/realty set maxextensions <value> [region]` | Limit how many times a rental can be extended (`-1` is unlimited). |
| `/realty set landlord <party> [region]` | Set a lease's landlord. |
| `/realty set tenant <player> [region]` | Set a lease's tenant. Tenants are always players. |
| `/realty set titleholder <party> [region]` | Set a freehold's owner. |
| `/realty set authority <party> [region]` | Set a freehold's authority: the party, often a government, whose managers can run the plot's offers and auctions and choose its levy. |
| `/realty unset <price\|titleholder\|tenant> [region]` | Clear one of those settings. Clearing the price takes a freehold off sale. |
| `/realty add <name> [region]` | Let a player, firm, firm role, government account or group build on the plot. |
| `/realty remove <name> [region]` | Take that access away. |
| `/realty transfer <party> [region]` | Give your freehold to another party. This also clears its sale price. |

> [!NOTE]
> These are for plot owners, landlords and authorities; several are limited to
> staff. See [Permission nodes](#permission-nodes) for the shipped defaults.

`set` and `unset` also accept `--now`; see
[Changing occupied leases](#changing-occupied-leases). Giving a role to the party
that already holds it is refused, and so is changing a freehold's owner while a
buyer is paying for it. A freehold's price can't be set while the plot is being
auctioned, and can't be set or cleared while a buyer is paying for it.

To give a plot to an account or a permission group with `transfer` or
`set titleholder`, you must be an authorizer of that account, or of the account
the group is mapped to. The command's `.others` node lifts this.

### Letting others build

`/realty add` and `/realty remove` take one of these names:

| Typed | Who may build |
|---|---|
| `/realty add Steve` | The player Steve. |
| `/realty add bus:Acme` | Everyone the firm Acme employs. |
| `/realty add bus:Acme/Architect` | Acme's employees with the role Architect. |
| `/realty add gov:Interior` | Members and authorizers of that government account. |
| `/realty add grp:builders` | The permission group `builders`. |

A name without a prefix is always a player here, and a name that matches no
player is refused. Quote a name with a space in it:
`bus:"Acme Inc./Site Architect"`. Someone who is hired, fired or promoted gains or
loses access at the server's next check, which runs every five minutes unless
staff changed it. An entry for a closed firm or an archived account lets nobody in.

### Agents (sanctioned auctioneers)

An **agent** is authorised to run auctions and handle offers on your plot for you. Agents
are *not* added as plot members — they can't build or change the plot, only manage its
auctions and offers.

| Command | What it does |
|---|---|
| `/realty agent invite <player> [region]` | Invite a player to act as your agent. |
| `/realty agent invite accept [region]` | Accept an agent invite. |
| `/realty agent invite reject [region]` | Reject an agent invite. |
| `/realty agent invite withdraw <player> [region]` | Withdraw an invite you sent. |
| `/realty agent remove <player> [region]` | Remove an agent. |

Agents, their open invites and their fees end when the plot changes owner. Nobody
can be the agent of a plot whose owner they act for.

### Tags & signs

| Command | What it does |
|---|---|
| `/realty tag add <tag> [region]` | Tag a plot (for searching). |
| `/realty tag remove <tag> [region]` | Remove a tag. |
| `/realty tag list` | List the tags you can apply. |
| `/realty tag clear [region]` | Clear all tags. |
| `/realty sign place <region>` | Make the sign you're looking at an info sign for a plot. |
| `/realty sign remove` | Remove an info sign (the one you're looking at). |
| `/realty sign list [region]` | List a plot's signs. |

Tag commands check your permissions only, not who owns the plot: the command's
node plus the tag's own `realty.tag.<tag>` node. `sign place` does not put a sign
down: place one first, then look at it from within five blocks. It works for a
lease whose landlord you manage, on a sign that stands where you're allowed to
build.

### Subregions

A **subregion** is a rentable plot carved out of a freehold with the selection
wand. Its rent normally goes to the parent plot's owner, not to whoever creates it.

| Command | What it does |
|---|---|
| `/realty subregion wand` | Get the footprint selection wand. |
| `/realty subregion clear` | Clear your selection. |
| `/realty subregion confirm` | Open the height and terms dialog for the selected footprint. It names the landlord before you confirm. |
| `/realty subregion delete <region>` | Delete a subregion whose landlord you manage. The first run says what will happen and shows a link that confirms it by running the command with `--confirm`. |
| `/realty subregion delete cancel <region>` | Cancel a delete that is waiting for the tenant to leave. |
| `/realty subregion redefine <region>` | Reshape a vacant subregion to your wand selection, through a height dialog and a confirm dialog. |
| `/realty rename <region> <name>` | Rename a subregion whose landlord you manage. Letters, digits and hyphens only. |

A vacant subregion is deleted at once. A rented one is closed to new tenants and
deleted when its lease ends; if the lease isn't already ending, the command gives
the tenant the usual termination notice. `subregion delete cancel` reopens the
plot to tenants but leaves that termination in place. To keep the tenant, use
`/realty terminate cancel`, which cancels both.

## Buying for a firm, account or group

A firm, a government account or a mapped permission group can own freeholds and
buy them with its own money. Add `--as` to `buy`, `offer send`, `offer pay`,
`offer withdraw`, `auction bid` and `auction paybid`:

```text
/realty buy --as bus:Acme
/realty auction bid 12000 --as bus:Acme
```

You must be an **authorizer** of the account that pays. No staff permission
replaces that. Refunds go back to the account that paid. You can't buy, bid on or
make an offer for a plot whose owner or authority you act for.

What people may do with a plot an account holds:

| Action | Who |
|---|---|
| Build | Members and authorizers of the account. |
| Change who may build, create subregions, cancel an auction, turn offers on or off, reject offers | Members and authorizers. A server can restrict these to authorizers. |
| Set or clear the price, accept an offer, start an auction, transfer the plot, appoint agents, set fees | Authorizers. |
| Spend the account's money with `--as` | Authorizers. |

For a firm, the authorizers are the proprietor and staff whose role has
`money.authorize`; staff whose role has only `money.spend` are members. Where
firm roles still use bundles, `ADMIN` includes `money.authorize` and `FINANCIAL`
includes only `money.spend`. See [firm roles](/docs/concepts/permissions-and-roles#firm-roles)
and [who can see and spend](/docs/guides/business-accounts#who-can-see-and-spend).
Other employees can build only where they are let in with `/realty add`.

A plot a permission group holds works the same way with different people: the
players in the group build on it and take the members' part, and the authorizers
of the account the group is mapped to take the authorizers' part.

Realty reads an account's members and authorizers directly. Someone who reaches
an account only through a permission group is not counted: add that group to the
plot with `/realty add grp:<group>`.

When a firm is disbanded, its plots, leases, fees and refunds pass to its
proprietor at the server's next check. Its agents end, and its bids and offers
are withdrawn and refunded to the proprietor.

## Naming a party

Wherever a command takes a `<party>`, the name says what it is:

| Typed | Means |
|---|---|
| `Steve` | Whichever party has that name. Refused, with the choices listed, if more than one type has it. |
| `plr:Steve` | The player Steve only. |
| `gov:Interior` | The government account Interior. |
| `bus:Acme` | The firm Acme's default account. |
| `sys:Name` | One of your own system accounts. |
| `grp:mayors` | The permission group `mayors`, once staff have mapped it to an account. |
| `#123`, `gov:#123` | Treasury account 123. With a prefix, it must be of that type. |
| `"Acme Inc."`, `bus:"Acme Inc."` | A name with a space in it. |

A player is matched only if they have joined the server. An account can't be
named if it is archived or needs authorization for each transfer. `/realty add`,
`/realty remove` and the `<offerer>` of an offer read a bare name differently: it
always means a player.

Use a prefix or `#<id>` in anything you save, such as a command block. A bare
name that works today is refused later if a new account or group takes the same
name.

| Command | What it does |
|---|---|
| `/realty group map <group> <account>` | Map a permission group to the Treasury account that pays and is paid for it. |
| `/realty group unmap <group>` | Remove a mapping. Refused while contracts or history name the group. |
| `/realty group list` | List the mappings and how many contracts use each. |

## Changing occupied leases

`set price`, `set duration` and `set maxextensions` accept `[--now]`. On a vacant
lease or a freehold, the holder's change applies at once. On a rented lease,
without `--now`:

- A **landlord's** change waits until the next renewal.
- A **tenant's** change is a request the landlord must accept.
- Any change is refused while the lease is ending.

| Command | What it does |
|---|---|
| `/realty modify inbox` / `outbox` | List the requests waiting for you, or the ones you sent. |
| `/realty modify accept [region]` | As landlord, accept a tenant's request. |
| `/realty modify reject [region]` | Reject it. |
| `/realty modify withdraw [region]` | Withdraw a request you sent, or as landlord a change waiting for the next renewal. |
| `/realty terminate [region] [--now]` | Give notice to end a lease. `--now` ends it at once and needs `realty.command.terminate.now`. |
| `/realty terminate cancel [region]` | Cancel a termination you started. This also cancels a waiting subregion delete. |
| `/realty rentable <true\|false> [region]` | Open or close a lease to future tenants without evicting the current one. |

`--now` on `set` and `unset` needs `realty.command.set.now` and applies a change
immediately. On a rented lease, changing the landlord, tenant or owner and setting
unlimited extensions (`-1`) all require `--now`. `set authority` takes no `--now`.

How many extensions you may give a lease is capped by your permissions:
`realty.leasehold.extensions.<n>` allows at most `n`, and
`realty.leasehold.extensions.unlimited` allows any number. With neither, a lease
you set up cannot be extended. The cap applies when you create a lease, set
`maxextensions` or accept a tenant's request, and never stops you lowering a limit.
The console is not capped, and neither is staff acting through
`realty.command.set.maxextensions.others` or `realty.command.modify.others`.

## Staff & admin

| Command | What it does |
|---|---|
| `/realty create leasehold <name> <price> <duration> <maxExtensions> [--landlord <party>]` | Create and register a rentable plot. |
| `/realty create freehold <name> [--price <price>] [--titleholder <party>] [--authority <party>]` | Create and register a for-sale plot. |
| `/realty register leasehold <price> <duration> <maxExtensions> [--landlord <party>] [region]` | Register an existing region as a rentable plot. |
| `/realty register freehold [--price <price>] [--titleholder <party>] [--authority <party>] [region]` | Register an existing region as a for-sale plot. |
| `/realty delete <region> [true\|false]` | Remove a plot from Realty. Add `true` to delete the WorldGuard region too, which needs `realty.command.delete.includeworldguard`. |
| `/realty rename <region> <name>` | With `realty.command.rename.others` or from the console, rename any registered region. |
| `/realty redefine <region>` | Reshape any registered region to your WorldEdit selection. There is no confirmation step. |
| `/realty tp <region>` | Teleport to a plot. |
| `/realty sync` | Re-check now who may build on plots held by, or opened to, firms, accounts and groups, instead of waiting for the next check. |
| `/realty cleanup tags` | Remove unused tags. |
| `/realty reload` | Reload configuration. |
| `/realty module list` | List loaded modules. |
| `/realty module reload <module>` | Reload a module. |
| `/realty schematic capture [region] [--force]` | Capture a plot's exterior preview for the property website. Players only. `--force` skips the cooldown, not the volume limit. |

Schematic capture stores a hollow exterior preview in Realty's own format. It
omits interior and world-position data, cannot be loaded by WorldEdit and is **not a
backup or a restore facility**. As well as the node, you must be a member of the
plot or one of the people who run it, unless you hold
`realty.command.schematic.capture.others`.

From the console, name the region. The console can run `info`, `history`, `list`
with a name, `set`, `unset`, `add`, `remove`, `transfer`, `tag`, `register`,
`delete`, `rename`, `auction info`, `auction cancel`, `fee list`, `levy list`,
`group`, `sync`, `cleanup tags`, `reload`, `module`, `help` and `version`, and
is not held to the role checks. Every other command needs a player.

Renaming a region breaks web links to its old name and applies its flag profile
again, which removes flags set on it by hand. Reshaping a region deletes its
captured preview. See
[Realty operations](/docs/admin/realty-operations) for upgrades, default parties
and payments that need staff attention.

## Permission nodes

Realty nodes follow the command path: **`realty.command.<path>`**. For example
`/realty buy` → `realty.command.buy`, `/realty offer send` → `realty.command.offer.send`,
`/realty agent invite accept` → `realty.command.agent.invite.accept`. (`/realty version`
is the only command with no permission — it's open to all.) Six command forms
use another command's node:

| Command | Node it uses |
|---|---|
| `/realty me` | `realty.command.list` |
| `/realty offer rejectall` | `realty.command.offer.reject` |
| `/realty subregion clear` | `realty.command.subregion.wand` |
| `/realty subregion delete cancel` | `realty.command.subregion.delete` |
| `/realty terminate cancel` | `realty.command.terminate` |
| `/realty group map`, `unmap` and `list` | `realty.command.group` |

The plugin ships each node open to everyone or to operators only. A server's
permissions plugin can change any of them, so this table shows the shipped
defaults, not what a particular server grants. A short form such as `.pay`
replaces the last part of the node written before it.

| Area | Open to everyone by default | Operators only by default |
|---|---|---|
| Looking around | `realty.command.info` · `.list` · `.search` · `.history` · `.help` | — |
| Getting a plot | `realty.command.buy` · `.rent` · `.extend` · `.unrent` | — |
| Offers | `realty.command.offer.send` · `.pay` · `.withdraw` · `.inbox` · `.outbox` · `.reject` · `.toggle` | `realty.command.offer.accept` |
| Auctions | `realty.command.auction.info` · `.bid` · `.paybid` | `realty.command.auction` *(start)*; `realty.command.auction.cancel` |
| Sale fees | `realty.command.fee.set` · `.remove` · `.list` · `.approve` · `.reject`; `realty.command.levy.set` · `.clear` · `.list` | — |
| Managing a plot | `realty.command.set.price` · `.duration` · `.maxextensions`; `realty.command.unset.price` | `realty.command.set.landlord` · `.tenant` · `.titleholder` · `.authority`; `realty.command.unset.titleholder` · `.tenant`; `realty.command.add`; `realty.command.remove`; `realty.command.transfer` |
| Agents | `realty.command.agent.invite.accept` · `.reject` | `realty.command.agent.invite`; `realty.command.agent.invite.withdraw`; `realty.command.agent.remove` |
| Tags & signs | `realty.command.tag.add` · `.remove` · `.list` | `realty.command.tag.clear`; `realty.command.sign.place` · `.remove` · `.list` |
| Subregions | — | `realty.command.subregion.wand` · `.confirm` · `.delete` · `.redefine`; `realty.command.rename` |
| Occupied leases | `realty.command.modify.accept` · `.reject` · `.withdraw` · `.inbox` · `.outbox`; `realty.command.terminate` | `realty.command.terminate.now`; `realty.command.rentable`; `realty.command.set.now` |
| Staff & admin | — | `realty.command.create.leasehold` · `.freehold`; `realty.command.register.leasehold` · `.freehold`; `realty.command.delete`; `realty.command.redefine`; `realty.command.tp`; `realty.command.sync`; `realty.command.cleanup.tags`; `realty.command.reload`; `realty.command.module.list` · `.reload`; `realty.command.group`; `realty.command.schematic.capture` |

A node lets you run the command; Realty still checks that you hold the right role
on the plot. These staff nodes, all operators-only by default, lift that check or
add to a command:

| Node | Effect |
|---|---|
| `realty.command.<path>.others` | Act on a plot you hold no role on. Declared for `set price`, `set duration`, `set maxextensions`, `set landlord`, `set tenant`, `set titleholder`, `unset price`, `unset titleholder`, `unset tenant`, `add`, `remove`, `transfer`, `rename`, `auction cancel`, `terminate`, `rentable`, `subregion delete`, `subregion redefine` and `schematic capture`. On a rented lease it does not replace `--now`: without it, a term change still waits for the next renewal. |
| `realty.command.modify.others` | Accept, reject or withdraw any lease request. |
| `realty.command.offer.toggle.bypass` | Turn offers on or off on any plot. |
| `realty.command.levy.bypass` | Set or clear a levy for any plot or authority. |
| `realty.command.subregion.confirm.bypass` | Create a subregion on a plot you don't run. |
| `realty.command.sign.place.bypass` | Place a sign for any plot. |
| `realty.command.delete.includeworldguard` | Delete the WorldGuard region with the plot. |
| `realty.command.schematic.capture.force` | Skip the capture cooldown. |
| `realty.bypass.conflict-of-interest` | Buy, bid on or make an offer for a plot whose owner or authority you act for. The owner or authority itself still can't buy its own plot. |
| `realty.leasehold.extensions.unlimited` | Give a lease any number of extensions. |

`set authority` has no `.others` node: `realty.command.set.authority` alone decides
who may change a freehold's authority. Neither `.others` nor any other staff node
lets someone spend an account's money with `--as`.
