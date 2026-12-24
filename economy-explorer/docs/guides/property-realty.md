---
title: Buying & renting property
order: 8
description: Buy a plot outright, rent one for a while, make an offer, or bid in an auction — for yourself or for your firm.
---

# Buying and renting property

Plots of land — homes, shops, farms — are bought and rented with the `/realty`
command. There are a few ways to get one: buy it outright, rent it for a set time, make
an offer to the owner, or win it at auction.

Most commands act on the plot you're **standing in**, so go to the property first. You
can also name a region explicitly where a command allows it.

## Look before you commit

```text
/realty info
```

Standing in a plot, this shows whether it's for sale or rent, the price, who owns
it, and any fees a sale would carry. Browse what's available with:

```text
/realty search
/realty list                # what you already own or rent
```

## Buy a plot

If a plot has a sale price, buy it outright:

```text
/realty buy
```

The price leaves your balance and the plot becomes yours.

Some sales carry **fees**, such as a levy paid to the government or a fee for the
seller's agent. When one applies, `/realty buy` first shows you the price, each
fee and the total, with a link to confirm. Nothing is bought until you click it.
If the total changes before you confirm, you're shown the new one instead.

## Rent a plot

If a plot is offered for rent, take it for its set period:

```text
/realty rent
```

Renting lasts a fixed time, then expires. Before it runs out you can extend it (up to
the limit the landlord allows):

```text
/realty extend
```

> [!WARNING]
> When a rental **expires**, you lose access to the plot and it returns to the
> landlord. Keep an eye on the clock and `/realty extend` in good time.

Done with a plot before the term is up? End the rental early and get a **prorated
refund** for the unused time:

```text
/realty unrent
```

## Make an offer

Not for sale at a fixed price? Propose your own to the owner:

```text
/realty offer send 50000
```

A plot only takes offers once its owner has turned them on. If they haven't,
you're told so, and you'll need to ask them. A plot that is being auctioned takes
no offers until the auction is over.

Then track and complete it:

```text
/realty offer outbox        # offers you've made
/realty offer pay 50000     # pay toward an accepted offer
/realty offer withdraw      # take an offer back
```

If you're the owner, turn offers on for your plot first. Incoming offers then
show up in your inbox:

```text
/realty offer toggle true
/realty offer inbox
/realty offer accept Steve
/realty offer reject Steve
```

An offer from a firm is named with its prefix, such as
`/realty offer accept bus:Acme`. Accepting an offer needs a permission that the
plugin gives only to operators until your server grants it more widely, and an
agent needs it too. Ask staff if `/realty offer accept` is refused.

## Bid at auction

Some plots are sold by auction. Check it, then bid:

```text
/realty auction info
/realty auction bid 12000
```

If you win, pay what you bid, plus any fees you were shown:

```text
/realty auction paybid 12000
```

> [!WARNING]
> Accepted offers and winning bids have a **payment deadline**. What you pay waits
> in a holding account until you've paid in full. If the deadline passes first,
> the sale is off, everything you paid is refunded, and an auctioned plot passes
> to the next bidder — so finish paying promptly.

## Buy for your firm

A firm or a government account can own plots and pay for them itself. Add `--as`
and the buyer's name to `buy`, `offer send`, `offer pay`, `offer withdraw`,
`auction bid` and `auction paybid`:

```text
/realty buy --as bus:Acme
/realty auction bid 12000 --as bus:Acme
```

You need to be an **authorizer** of the account that pays. For a firm, that's the
proprietor and staff whose role has `money.authorize`; see
[who can see and spend](/docs/guides/business-accounts#who-can-see-and-spend).
If your firm's roles still use bundles, that means `ADMIN`: `FINANCIAL` lets
someone spend the firm's money but not buy land with it.
Refunds go back to the account that paid.

Everyone who is a member or authorizer of the account can build on its plots. Only
authorizers can sell one, set its price or give it away. To move a plot you hold
personally into your firm, use `/realty transfer bus:Acme`. You must be an
authorizer of the firm to give it a plot, and the command needs a permission your
server may reserve for staff.

If the firm is later disbanded, its plots pass to its proprietor.

## Let others build

Where your server lets owners manage access, add people to your plot:

```text
/realty add Steve                  # one player
/realty add bus:Acme               # everyone Acme employs
/realty add bus:Acme/Architect     # Acme's staff with the role Architect
/realty add grp:builders           # a permission group
```

`/realty remove` takes the same names. A name without a prefix is always a
player. When a firm hires, fires or promotes someone, their access follows at the
server's next check, which runs every five minutes unless staff changed it.

## Let an agent run sales for you

Selling a freehold and want help? Invite an **agent** — a player you authorise to run
auctions and handle offers on your behalf:

```text
/realty agent invite Steve
```

Steve accepts with `/realty agent invite accept`. Remove one with
`/realty agent remove Steve`. An agent only manages your auctions and offers — they
aren't added to the plot and can't build on it or change its settings. An agent can
attach their own fee to the sale, which is paid only on a sale they ran. Agents
end when the plot changes owner; the new owner appoints their own.

## Property tax

Freehold owners can pay daily property tax, including while offline. Staff configure
ordered tag-based rules: each plot belongs to its first matching rule, and each
rule calculates a charge from your plot count in that rule. Exemptions and rates
vary by server. The shipped catch-all exempts two plots or fewer, but your server
may use different rules.

A firm that owns plots can be taxed too, from the firm's own account and on the
firm's own plot count, separately from yours. Whether firms and government
accounts pay is a server setting.

Check deductions in `/transactions` and ask staff about the effective policy;
these docs do not publish live Realty rates.

## Where to go next

- Every `/realty` command, including the admin and landlord options: the
  **[Realty reference](/docs/reference/realty)**.

## Changing lease terms and ending a lease with notice

A tenant can request a new price, duration or extension limit with `/realty set
price <value>`, `/realty set duration <duration>` or `/realty set maxextensions
<count>`. Review `/realty modify outbox`; the landlord checks `/realty modify
inbox` and accepts/rejects for the plot. Landlord changes normally apply at the
next renewal. Staff-only `--now` can apply an immediate change.

A landlord can only give as many extensions as their permissions allow, so a
request for more than that stays pending until it is withdrawn or rejected.

Either landlord or tenant may use `/realty terminate` to give notice (seven days
by default). If the paid term does not cover the notice, tenant-initiated
termination can charge whole extensions to cover it. Unused prepaid time is
refunded when termination takes effect. The initiator can use `/realty terminate
cancel`. A pending termination prevents ordinary `/realty unrent` from bypassing
that process. `/realty rentable false` stops future tenants without ending the
current tenancy. Read the returned date/charge before assuming the lease ended.

## Subplots and previews

Use `/realty subregion wand` to mark a footprint, `/realty subregion confirm` to
open the height/creation dialog and `/realty subregion clear` to discard it.
The server checks parent permission, geometry, minimum volume and forbidden tags.
The dialog names the landlord before you confirm: rent from a subplot normally
goes to the owner of the plot it was carved from.

A landlord can later rename a subplot with `/realty rename`, reshape a vacant one
with `/realty subregion redefine`, or remove it with `/realty subregion delete`.
Deleting a rented subplot gives the tenant the usual notice first; the subplot is
removed once they have left.

Where permitted, `/realty schematic capture` creates an exterior preview for the
property website. It is not a backup of your build. The
[Realty reference](/docs/reference/realty) covers firm, account and group
owners, sale fees, permissions and the remaining commands.
