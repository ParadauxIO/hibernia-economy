---
title: Treasury configuration
order: 11
description: Treasury's config.yml — accounts, currency, tax cycles, balance/income tax, salaries, and database.
---

# Treasury configuration

Treasury's settings live in `plugins/Treasury/config.yml`.

> [!CAUTION]
> Most changes here are picked up by **`/treasury reload`** (permission
> `treasury.admin.reload`) — it re-reads `config.yml` and `messages.properties` and
> refreshes salaries, balance-tax brackets/rates, source-income tax, government account
> names, and the log level live. A full **server restart** is only needed for `database.*`,
> the tax/salary schedule intervals, and `economy.format` (the currency pattern). Treasury
> is the economy system of record, so a bad `database.*` value or an invalid
> `economy.format` pattern will stop the plugin from enabling.
>
> `/treasury reload` checks `economy.format`, `economy.starting-balance`, the `tax.cycles.*`
> hours and days, and the `government.*-account` names before it applies anything. If a value
> is invalid, the reload is refused, the console names each bad key, and the running
> configuration is left as it was. The same checks run at startup and log each bad key.

Salary, personal balance-tax, and source-income-tax settings are parsed before
publication. Invalid YAML, malformed salary amounts, or invalid tax rates reject
the reload and keep the previous settings. Tax rates must be between 0 and 1;
salary amounts and balance-bracket thresholds must be non-negative. Startup still
uses the documented defaults and warning-based recovery.

An in-flight tax collection keeps its original rate and government account. A
scheduled payroll keeps its original amounts and funding account even if a reload
happens before its async payout. Subsequent operations use the new settings.

## Currency — `economy`

| Key | Default | What it does |
|---|---|---|
| `economy.format` | `$#,##0.00` | Java `DecimalFormat` pattern for displaying money. An invalid pattern stops startup. |
| `economy.currency-name.singular` | `Redmont Dollar` | Singular currency name (used by Vault and the API). |
| `economy.currency-name.plural` | `Redmont Dollars` | Plural currency name. |
| `economy.starting-balance` | `10000` | Amount seeded into a new player's account on first join. Affects **new** accounts only. |

## Government accounts — `government`

The display names of the bootstrapped government accounts, created automatically at
startup as unlimited faucet/sink accounts (their balance can go negative by design).

| Key | Default | What it does |
|---|---|---|
| `government.starting-balances-account` | `starting-balances` | Source account every new player's starting balance is paid from. |
| `government.tax-income-account` | `DCGovernment` | The **default tax destination** — the fallback for any tax with no/missing destination. |
| `government.fines-account` | `GovernmentFines` | Default destination for API fines issued without an explicit account. `/fine issue` and `/fine firm` use their named account; revocation refunds from the account recorded on the fine. |

> [!CAUTION]
> **Don't rename these once the server is live.** Renaming creates a *new* empty account
> under the new name and orphans the old one (which still holds the history). A fourth
> account, `Eco`, backs `/eco give|take` and is hard-coded (not configurable).

## Tax cycles — `tax.cycles`

Treasury fires a daily/weekly/monthly **event** on schedule; it collects nothing itself —
other plugins (Realty, Business) listen and collect during the cycle. Times are in the
**server's local time zone**.

| Key | Default | What it does |
|---|---|---|
| `tax.cycles.daily.enabled` / `.hour` | `true` / `3` | Daily cycle on/off and the hour (0–23) it fires. **Realty property tax runs here.** |
| `tax.cycles.weekly.enabled` / `.hour` / `.day-of-week` | `true` / `3` / `1` | Weekly cycle; day-of-week is 1=Mon … 7=Sun. **Business balance tax runs here.** |
| `tax.cycles.monthly.enabled` / `.hour` / `.day-of-month` | `true` / `3` / `1` | Monthly cycle; day-of-month 1–31. A day later than the month has runs on the last day of that month. |

> [!NOTE]
> A cycle with nothing registered to it fires and collects $0. If the server is down at
> the scheduled time, that run is simply missed — there's no catch-up.

## Personal balance tax — `tax.balance`

A wealth tax charged when a player logs in, prorated by time since their last login.

| Key | Default | What it does |
|---|---|---|
| `tax.balance.enabled` | `true` | Master switch. **If you delete the key it defaults to `false`** — set it explicitly. |
| `tax.balance.government-account` | `DCGovernment` | Government account that receives the tax. |
| `tax.balance.max-proration-weeks` | `4` | Longest absence, in whole weeks, that one login charge covers. The default follows the Taxation Act, s.7(3): a charge for a gap of more than a week is calculated on the elapsed time and may not exceed the amount that would be charged over 4 weeks. `0` means no limit. The charge is also capped at the balance. |
| `tax.balance.brackets` | *(see below)* | Balance-floor → weekly-rate table. |

Shipped brackets (rate is per week, applied to the **whole** balance — flat, not
marginal):

| Balance from | Weekly rate |
|---|---|
| $0 | 0% |
| $100,000 | 1.0% |
| $200,000 | 1.2% |
| $300,000 | 1.4% |
| $500,000 | 1.8% |

> [!WARNING]
> **Bracket keys must be integers.** Treasury loads the
> brackets via `getConfigurationSection("tax.balance.brackets").getKeys(false)` and parses
> each key as the balance floor. Bukkit/SnakeYAML treats a `.` in a YAML mapping key as a
> **path separator**, so a decimal key like `100000.00:` is read as a nested section
> (`100000` → `00`) rather than a scalar key. Invalid bracket structure rejects
> a strict reload; startup can skip invalid entries with warnings. Always use whole
> integer threshold keys; the value is the **weekly rate** at that balance floor:
>
> ```yaml
> tax:
>   balance:
>     brackets:
>       0: 0.0
>       100000: 0.01
>       200000: 0.012
>       300000: 0.014
>       500000: 0.018
> ```

> [!CAUTION]
> Brackets are **flat cliffs**, not marginal — a player at exactly $300,000 pays 1.4% on
> their *entire* balance. The actual charge is `balance × rate × (days since last login /
> 7)`. Emptying the bracket map doesn't disable it (it reverts to these defaults) — use
> `enabled: false`.

In effect on this server (what players see on [How tax works](/docs/guides/tax)):

```live
balance-tax
```

## Income tax — `tax.source-income-tax`

An optional tax on money **deposited** through Vault (income), charged to the recipient.

| Key | Default | What it does |
|---|---|---|
| `tax.source-income-tax.enabled` | `false` | Master switch (off on the shipped config). |
| `tax.source-income-tax.default-rate` | `0.0` | Rate applied to any plugin not listed below (`0.08` = 8%). |
| `tax.source-income-tax.government-account` | `DCGovernment` | Where the income tax goes. |
| `tax.source-income-tax.plugin-rates` | *(empty)* | Per-plugin rate overrides, keyed by the **case-sensitive** Bukkit plugin name. |

> [!CAUTION]
> When enabled with a non-zero `default-rate`, this taxes **every** Vault deposit from
> **every** plugin. Scope it with `plugin-rates` and keep `default-rate: 0.0` unless you
> mean it. A misspelled plugin name silently falls through to the default rate.

In effect on this server:

```live
income-tax
```

## Published rates — `economy_config`

Treasury writes the tax rates it is applying to the `economy_config` table on every
start and every `/treasury reload`, and the tables on this page, on
[How tax works](/docs/guides/tax) and at `GET /api/v1/config/tax` on the REST API
read them from there. So **to change what players are told, change `config.yml` and
reload** — there is no copy of the numbers in the docs to edit.

- What is published is what Treasury actually uses. At startup an entry it skips (bad
  number, rate outside 0–1) is left out, and an empty bracket map shows the defaults. A
  reload with an invalid rate is rejected, so the published rates stay as they were.
- A disabled tax still shows its rates, marked as switched off.
- If the write fails (for example the schema migration `V32` isn't applied yet),
  Treasury logs a warning and carries on; the docs keep showing the last published
  rates, or "not available" if there are none.

## Salaries — `salaries`

Recurring pay to online players based on their LuckPerms group.

| Key | Default | What it does |
|---|---|---|
| `salaries.enabled` | `true` | Master switch. |
| `salaries.government-account` | `DCGovernment` | Unlimited faucet account salaries are paid from. |
| `salaries.interval` | `900` | Seconds between payout cycles (900 = 15 minutes). |
| `salaries.amount` | *(group → amount map)* | Per-LuckPerms-group salary, e.g. `senator: 65.0`. |
| `salaries.skip-afk` | `true` | Skip online-but-AFK players when paying out. |
| `salaries.afk-context-key` | `afk` | LuckPerms context key checked for AFK status. |
| `salaries.afk-context-value` | `true` | Context value that marks a player as AFK. |

Behaviour: requires **LuckPerms**; pays **online players only**; a player in several
salaried groups gets the **single highest** amount (never the sum); group names match
**case-insensitively**; groups set to `0` are intentionally unsalaried. Inherited groups
count. With `skip-afk: true` (the default), online players whose LuckPerms `afk=true`
context is set are **skipped** for that cycle; set `skip-afk: false` to pay AFK players too.

> [!CAUTION]
> If `salaries.government-account` doesn't name an existing government account, **the
> whole payroll silently does nothing** every cycle (just a log warning). This is the
> easiest salary mistake to make.

## Command limits — `limits`

| Key | Default | What it does |
|---|---|---|
| `limits.leaderboard-cache-seconds` | `30` | `/baltop` pages and the `/economy` totals are recomputed at most this often. A figure can be up to four times this old before it is dropped. `0` turns the cache off. |
| `limits.export-cooldown-seconds` | `60` | Seconds a player waits between two `/transactions export` runs. `0` turns the wait off; a player can still run only one export at a time. |

Both follow `/treasury reload`.

## Notifications & misc

| Key | Default | What it does |
|---|---|---|
| `tax.webhook.enabled` / `tax.webhook.url` | `false` / *(empty)* | Posts a Discord summary after each tax cycle. A blank URL disables it even when enabled. |
| `fines.webhook.enabled` / `fines.webhook.url` | `false` / *(empty)* | Posts a Discord notification when a fine is issued or revoked. A blank URL disables it even when enabled. |
| `bytebin.post-url` / `bytebin.base-url` | `pastes.paradaux.io` | Paste service the CSV transaction-export uploads to (must be a matched pair). |
| `logging.level` | `WARN` | Log verbosity: `TRACE/DEBUG/INFO/WARN/ERROR/OFF`. `INFO` shows cycles, account creation, and admin money commands. |

## Database — `database`

Connection and HikariCP pool settings (`host`, `port`, `database`, `username`,
`password`, and `pool.*`). Pool values are parsed as numbers at startup — a non-numeric
value stops the plugin enabling. Keep `pool.maximum-size` (default 30) within the
database's connection limit across all plugins. **Change credentials in production.**
