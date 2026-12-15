---
title: Overview
order: -1
description: How money, businesses, shops, and property work on the server — and the commands you use to run them.
---

# Economy documentation

Welcome! This is the player guide to the server economy. It explains how to **earn,
spend, and manage money** in-game — running a business, hiring staff, selling things
through ChestShops, and buying or renting property — and lists every command you'll
need along the way.

These docs cover in-game commands, the website, and integrations. See
[Using the Explorer](/docs/guides/using-the-explorer) to browse balances, markets,
and money flow, or return to the [Economy Explorer](/).

## New here? Start with the basics

Business, Treasury, ChestShop, and TreasuryAPI use light blue for plugin names,
headings, commands, and highlighted values, with light grey labels and metadata.
Green marks money and success, soft red marks errors and deductions, and yellow
draws attention to warnings. Chat background opacity and resource packs can affect
how these colours appear.

You already have a balance the moment you join. The three commands you'll use most:

```text
/bal                 Check your balance
/pay <player> <amount>   Send money to someone
/transactions        See where your money went
```

> [!TIP]
> Type `/baltop` to see the richest players on the server.

## Guides

Step-by-step walkthroughs for the things players actually do:

- **[Getting started](/docs/guides/getting-started)** — balances, paying, and history.
- **[Using the Explorer & linking your account](/docs/guides/using-the-explorer)** — the
  website, signing in, and seeing your own data.
- **[Setting up a business](/docs/guides/setting-up-a-business)** — create a firm, fund
  it, and run it.
- **[Hiring & managing staff](/docs/guides/hiring-staff)** — offers, roles, promotions.
- **[Business accounts & money](/docs/guides/business-accounts)** — fund, split, and
  spend a firm's money.
- **[Direct debits](/docs/guides/direct-debits)** — agree to payments, set a limit or cancel an agreement.
- **[Selling with ChestShops](/docs/guides/chestshop-basics)** — build a shop sign.
- **[ChestShops for your firm](/docs/guides/chestshop-business)** — route sales to a
  business account.
- **[Government accounts](/docs/guides/government-accounts)** — department accounts and
  fines.
- **[Government API keys](/docs/guides/government-api-keys)** — give an app access to one department account.
- **[Buying & renting property](/docs/guides/property-realty)** — buy, rent, offer, and
  auction plots.
- **[How tax works](/docs/guides/tax)** — what's taxed, when, and how to track it.
- **[Government salaries](/docs/guides/salaries)** — automatic pay for official roles.
- **[Using the economy API](/docs/guides/api)** — for developers: get a key and build
  against the REST API.
- **[Webhooks](/docs/guides/webhooks)** — get a POST (or Discord message) when your
  account or firm moves money.

## Plugin reference

What each plugin is, who made it, and every command it provides:

- **[Treasury](/docs/reference/treasury)** — the server's money system: paying,
  balances, transactions, government accounts, fines.
- **[Business](/docs/reference/business)** — companies: firms, staff, roles, accounts,
  money, tax.
- **[ChestShop](/docs/reference/chestshop)** — automatic sign shops and their commands.
- **[Realty](/docs/reference/realty)** — land: buying, renting, offers, and auctions.

## Concepts

- **[Accounts & money](/docs/concepts/accounts-and-money)** — the kinds of accounts and
  how money moves.
- **[Permissions & roles](/docs/concepts/permissions-and-roles)** — who can do what.
- **[Glossary](/docs/concepts/glossary)** — quick definitions of the key terms.

## Stuck?

- **[FAQ & troubleshooting](/docs/faq)** — quick answers to the most common questions.

> [!NOTE]
> Some commands need a permission or a role — those are called out where they apply.
> If a command says "nothing happens", you probably don't have access to it yet.

- **[TreasuryAPI](/docs/reference/treasury-api)** — API keys, linking, password recovery and access commands.
