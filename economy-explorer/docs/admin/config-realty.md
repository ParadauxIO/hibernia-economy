---
title: Realty configuration
order: 14
description: The Realty property-tax formula and exemptions, sale levies, default parties, leases, signs, and tags. Config lives in plugins/Realty/.
---

# Realty configuration

Realty's config files live in `plugins/Realty/`. **`/realty reload` applies most changes live** — it re-reads every file below except
`database.yml`; `taxes.yml` changes take effect on the **next tax cycle** with no restart.
(The database file still needs a restart.)

Files: `taxes.yml`, `fees.yml`, `settings.yml`, `region-tags.yml`, `profiles.yml`,
`messages.yml`, `database.yml`.

This page describes Realty 2.7.0, the release this repository pins. The values
shown are the defaults the plugin ships, not a promise about a particular
server's deployed configuration. Check the deployed files and plugin version
(`/realty version`) before changing policy.

Each time it loads a file, on startup and on `/realty reload`, Realty adds what
the shipped file has and yours lacks:

- In `taxes.yml`, `fees.yml`, `region-tags.yml`, `profiles.yml`, `messages.yml`
  and `database.yml`, any missing key at any depth.
- In `settings.yml`, missing top-level keys only. A setting you wrote is kept
  whole, so a default's `type` is never added to a party you named.

It never changes a value you have, but it treats an empty list as missing. An
emptied `rules`, `levies` or `tags` list gets the shipped entries back; a list
with at least one entry is kept as written. After an upgrade, compare your files
with the reference copies Realty rewrites in `plugins/Realty/defaults/` on every
start.

---

# Property tax

Realty charges whoever holds the title to a freehold on Treasury's daily cycle,
including offline players. It needs the Treasury plugin and its daily cycle. A
titleholder is one of:

- **A player**, charged from their personal Treasury account.
- **A Treasury account**, such as a firm's, charged from that account. Whether a
  kind of account pays is set by `exempt-account-types`.
- **A permission group**, charged as the account it is mapped to. The account's
  plots and its groups' plots are counted together as one owner.

A freehold with no titleholder is not taxed.

## `taxes.yml` settings

| Key | Shipped default | Meaning |
|---|---|---|
| `enabled` | `true` | Master switch; use `false` to stop property-tax collection. |
| `government-account` | `DCGovernment` | Destination; a missing account falls back to Treasury's default with a warning. |
| `exempt-uuids` | `[]` | Players exempt from all property tax. |
| `exempt-account-types` | `business: false`, `government: true`, `system: true` | Which kinds of account pay nothing. As shipped, firms pay and government and system accounts do not. |
| `exempt-parties` | `[]` | Parties exempt from all property tax, named as in commands: `"bus:Acme"`, `"#42"`, or a player. An entry that does not resolve is logged and is **not** exempt. |
| `rules` | One catch-all rule below | Ordered rules; the first match owns each plot. |
| `rules[].match.all` / `.any` | omitted | All listed tags / at least one listed tag must match; when both exist, both conditions apply. Tag IDs are case-insensitive. |
| `rules[].formula` | See below | Total daily charge for an owner's plots assigned to this rule. |
| `rules[].exempt-threshold` | `0` when omitted; `2` in the shipped rule | Owners with this many plots or fewer **in this rule** pay nothing for that rule. |

The former top-level `default-formula` and `exempt-plot-threshold` are no longer
read. There is no separate federal tax outside the rules. A plot matching no
rule is untaxed. Missing/empty rules are refilled from shipped defaults on
startup and on reload; emptying the list is not the off switch.

> [!WARNING]
> Check `exempt-account-types` before plots are given to accounts. With the
> shipped values a firm starts paying property tax as soon as it holds more plots
> than a rule's `exempt-threshold`. Each firm is a separate owner with its own
> threshold, so plots split across several firms pay less than the same plots
> held by one owner.

## The formula

The shipped catch-all rule is:

```yaml
enabled: true
government-account: DCGovernment
exempt-uuids: []
exempt-account-types:
  business: false
  government: true
  system: true
exempt-parties: []
rules:
  - formula: "2.7 * (<plots> - 2) + 2.87 * (<plots> - 2)^2 + 0.0462 * (<plots> - 2)^3"
    exempt-threshold: 2
```

`<plots>` counts only that owner's plots assigned to the rule. Plots are counted
by region name, so two plots of one owner that share a name in different worlds
count as one, with their tags combined. Each formula runs
once per owner/rule; positive charges are summed and the total rounded down to
cents. Zero/negative results do not credit money. Supported operations include
`+`, `-`, `*`, `/`, `^`, parentheses and decimals; multiplication must be explicit.

## What it actually costs (worked example)

These are **shipped-default examples**, not live rates:

| Plots in the catch-all rule | Daily tax |
|---:|---:|
| 1–2 | $0.00 |
| 3 | $5.61 |
| 5 | $35.17 |
| 10 | $228.93 |
| 20 | $1,247.91 |

## Local-government overrides (`rules`)

Put narrow rules before broad ones. For example, replacing the rules with this
list exempts residential plots and charges $12 per commercial/industrial plot
when an owner has more than two plots in that category:

```yaml
rules:
  - match:
      any: [residential]
    formula: "0"
  - match:
      any: [commercial, industrial]
    formula: "12 * <plots>"
    exempt-threshold: 2
```

A plot with both residential and commercial tags goes into the first rule only.
Other plots are untaxed in this example. Above the threshold the formula applies
to the whole matched count; it is not an allowance subtracted from that count.
An invalid formula is dropped with a warning and its plots can fall through to a
later matching rule. A catch-all placed first prevents later rules from matching.

Rules are compiled when a cycle runs, not when the file is loaded. A formula
that does not parse is therefore reported at the next cycle, as
`Ignoring property-tax rule #<n> — invalid formula`, where `<n>` counts rules
from 0. If no rule is usable the cycle logs `No usable property-tax rules
configured — no property tax will be charged`.

## How it's charged

Treasury transfers the charge from the owner's account to `government-account`:

- A player pays from their personal Treasury account. A player with no personal
  account is skipped with a warning.
- An account pays from itself. One that does not exist, is archived or otherwise
  cannot be charged is skipped with a warning.
- An owner whose paying account is the receiving account is not charged.

Before collecting, Realty passes the plots of disbanded firms to their
proprietors, so the new owner is charged. If that takes longer than 60 seconds it
collects anyway and logs that a closed firm still holding plots was not charged.

Treasury enforces funding/overdraft rules; Realty logs collected, skipped and
failed results (`Daily property tax cycle: … collected, … skipped, … failed`)
and does not evict for tax debt. Deduplication covers the same owner and **same
cycle timestamp**. Manual `/tax trigger daily` creates a new timestamp and can
charge again.

## Tuning the tax

1. Back up `taxes.yml`; record the current rule order, tags, exemptions
   (`exempt-uuids`, `exempt-account-types`, `exempt-parties`) and destination
   account.
2. Calculate representative owners' charges per rule before editing, including
   owners on either side of each threshold, plots matching several tags, and
   any firm or account that holds plots.
3. Run `/realty reload`. If it reports an error, the file did not load: restore
   the saved file and reload. Check `/tax status` for Realty's daily
   integration. A reload does not check formulas or `exempt-parties`.
4. Verify the next scheduled cycle. Read the log for a dropped rule or an
   `exempt-parties in taxes.yml` warning, which appear only when a cycle runs,
   then check Treasury's transactions and Realty's summary line. Rehearse manual
   triggers only on disposable staging accounts. Reloading the old settings
   changes future charges; it does not refund charges already made.

---

# Sale fees and levies (`fees.yml`)

A freehold sale can carry fees: a percentage of the price paid to someone other
than the seller. Players with a role on a plot attach their own with
`/realty fee`; see the [command reference](/docs/reference/realty#sale-fees).
`fees.yml` defines the server's **levies**, the fees whose rates only the server
owner sets.

Each plot uses at most one levy: the one chosen for the plot, else the one its
authority chose, else the levy marked `default`. Realty never falls back to
another levy. A levy applies only when it is enabled, its `authority-kind` allows
the plot's authority, and one of its rules matches the plot's tags. Otherwise the
sale pays no levy.

| Key | Meaning |
|---|---|
| `name` | Unique name, used by `/realty levy set <levy>`. A levy with no name is dropped, and so is a second levy with the same name. |
| `enabled` | `true` to charge the levy. |
| `default` | `true` for the levy used by plots that have not chosen one. At most one levy may be the default; with more than one, Realty logs an error and loads **no** levies. |
| `paid-by` | `buyer` (on top of the price) or `seller` (out of the price). A levy without it is dropped. |
| `recipient` | `authority`, or omitted, pays the plot's authority. To pay a named party, write it as in `settings.yml`, such as `{ name: DCGovernment, type: government }`. A levy whose recipient cannot be resolved is dropped with an error. |
| `authority-kind` | Optional: `personal`, `business`, `government` or `system`. Only plots whose authority is that kind can use the levy. A group authority counts as the kind of the account it is mapped to, so `group`, which the shipped file's comment also lists, matches no plot: a levy limited to it is never charged. |
| `rules` | First matching rule wins, as in `taxes.yml`. `match.all` / `match.any` select by tag; a rule with no `match` covers every plot. |
| `rules[].tiers` | `{ from-plots, percent }` entries. The tier with the highest `from-plots` at or below the **buyer's** plot count applies; with no such tier the sale pays no levy. `percent` must be 0–100 and `from-plots` 0 or more, or the levy is dropped. |

The tier is chosen by the buyer's plot count even when the seller pays the levy.
An account and the groups mapped to it count as one buyer.

The shipped file defines one levy, switched off:

```yaml
levies:
  - name: national-levy
    enabled: false
    default: true
    paid-by: buyer
    recipient: authority
    authority-kind: government
    rules:
      - match:
          any: [residential]
        tiers:
          - { from-plots: 0, percent: 0 }
          - { from-plots: 3, percent: 5 }
          - { from-plots: 10, percent: 15 }
```

Enabled as written, a buyer who already holds 0–2 plots pays nothing, 3–9 plots
pays 5% and 10 or more pays 15%, on residential plots whose authority is a
government account or a group mapped to one. No fee is charged on any sale until
a levy is enabled or a player attaches a fee.

Levy choices are made in game by a manager of a plot's authority with
`/realty levy set <levy> [region] --authority`, or `--all` for every plot of
that authority; `realty.command.levy.bypass` lets staff do it for any plot. A
choice that names a levy no longer in `fees.yml` is ignored, with a warning at
startup. While a sale is open on a plot its levy cannot be changed, and an
authority-wide change leaves that plot on the levy it had.

After editing `fees.yml`, run `/realty reload` and read the log: Realty reports
each levy it dropped and why. If the file cannot be compiled at all, the levies
already in use are kept.

---

# Other settings

## `settings.yml`

| Key | Default | What it does |
|---|---|---|
| `default-freehold-authority` | `{ name: GovSecurity, type: government }` | Default authority party; must resolve. |
| `default-leasehold-landlord` | `{ name: GovSecurity, type: government }` | Default landlord party; must resolve. |
| `default-freehold-titleholder` | *(unset)* | Optional default owner of a new freehold; any type of party, e.g. `{ name: Steve, type: player }`. Leave it out for no titleholder. |
| `escrow` | *(unset)* | **Vault-only servers:** the player whose account holds sale instalments until a sale finishes, e.g. `{ name: Steve }`. Ignored with Treasury, where Realty creates its own `Realty Holding` account. |
| `date-format` | `EEE, d MMMM yyyy (HH:mm)` | Date format used in messages and on signs. |
| `offer-payment-duration-seconds` | `86400` (24h) | How long a buyer has to pay after an offer is accepted before it expires and refunds. |
| `subregion-min-volume` | `20` | Minimum block volume for a subregion selection. |
| `subregion-tag-blacklist` | *(empty)* | Regions with any of these tags can't be used as a subregion parent. |
| `profile-reapply-per-tick` | `10` | How many region profiles are re-applied per tick on startup/reload (lower = less lag). |
| `account-managers` | `members` | Who may act for a Treasury account that is a landlord, titleholder or authority: `members` (its direct members and authorizers) or `authorizers`. Handing the role on, and selling or pricing land the account holds, always needs an authorizer. |
| `plot-access-sync-seconds` | `300` | How often Realty brings the people who may build because of an account, firm or role into step with Treasury and Business. Values below `60` are raised to `60`. `/realty sync` runs it at once. |
| `lease-termination-notice-seconds` | `604800` | Seven-day minimum termination notice. |
| `subregion-wand-material` | `GOLDEN_AXE` | Footprint selection tool. |
| `teleportation-starting-height` | `80` | Starting height for safe-location search in tall plots. |
| `schematic-capture-cooldown-seconds` | `3600` | Per-region preview capture cooldown; `0` disables. |
| `schematic-max-volume` | `1000000` | Capture volume limit in blocks; `0` disables, `--force` does not bypass. |
| `schematic-capture-blocks-per-tick` | `20000` | Capture work budget per tick. |

Neither Treasury nor Business announces a staffing change, so someone who is
fired can keep building on a firm's plots until the next sync. Lower
`plot-access-sync-seconds` if that window matters on your server.

> [!NOTE]
> Lease **term, price, and max-extensions** are set per-plot with commands (`/realty
> create leasehold …`, `/realty set duration`, etc.), not in config. The expiry sweep runs
> every minute and is not configurable. Expired leases return the plot to the landlord and
> notify both parties; ending a lease early (`/realty unrent`) gives a prorated refund.
> How many extensions a player may give a lease is capped by permission, not config:
> see [Realty operations](/docs/admin/realty-operations#extension-caps).

## Naming a party in `settings.yml` and `fees.yml`

The default parties, `escrow` and a levy's `recipient` are written as an object:

| Key | Meaning |
|---|---|
| `name` | The party's name. A name with a space needs no quotes here. A system account is named as `#<id>`, and so is a business account when the Business plugin is not installed. |
| `uuid` | For a player, may be given instead of `name`. |
| `type` | `player`, `government`, `business`, `system` or `group`. |

Without a `type`, the name is looked up as every type and must match exactly
one. Before 2.6.0 an untyped name meant a player; one that now matches something
else is logged as a warning, and one that matches two parties does not resolve.
Give every party a `type`, or name an account as `#<id>`, so a later account or
group with the same name cannot change what the setting means.

Every default must resolve at startup. One that does not is logged as an error,
and the commands that need it refuse to run unless an explicit valid party is
supplied. A `default-freehold-titleholder` that is set but does not resolve makes
freehold creation refuse unless `--titleholder` is given, rather than create a
plot nobody holds. The old `default-*-uuid` settings are no longer read.
The packaged defaults name `GovSecurity`, which may not exist on your server.

## Region tags (`region-tags.yml`)

Defines the tag vocabulary used for searching, for tax `rules` and for levy `rules`. Each tag has a display
name and a permission node controlling who can apply it. Ships with three (OP-only by
default):

| Tag | Permission |
|---|---|
| `residential` | `realty.tag.residential` |
| `commercial` | `realty.tag.commercial` |
| `industrial` | `realty.tag.industrial` |

Tags are stored per region and world, and `/realty tag add` refuses a region that
is not registered with Realty.

## Signs (`profiles.yml`)

Realty signs aren't a standalone config — they're defined inside **region flag profiles**
in `profiles.yml`, layered by plot state (`FOR_SALE`, `SOLD`, `FOR_LEASE`, `LEASED`). A
profile can set WorldGuard flags/priority and a `sign:` block with up to four MiniMessage
`lines:` (placeholders like `<region>`, `<price>`, `<duration>`, `<time_left>`) plus
right/left-click commands. **`profiles.yml` ships fully commented out** — no profiles are
active until you add them.

Flags and signs are redrawn whenever a value they show changes: after a change
to price, duration or extension limit, a lease extension, a landlord or
authority change, an auction starting or being cancelled, and when the scheduler
ends a lease or an auction. Because the profile is applied again each time, a
flag set on the region by hand is removed on each of those changes.
A grouped profile lists regions by name, so update it after `/realty rename`.

## Database (`database.yml`)

`url`, `username`, `password` for the MariaDB connection. Empty `url` disables DB-backed
features. Database changes need a **restart** (not just `/realty reload`).

Realty owns its own schema migration; economy Flyway does not upgrade its
separate database. See [Realty operations](/docs/admin/realty-operations) for the
upgrade order from each earlier release, the holding account, permission changes,
modules and preview service checks.
