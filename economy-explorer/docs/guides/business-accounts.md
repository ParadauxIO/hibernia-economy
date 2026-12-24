---
title: Business accounts & money
order: 4
description: Fund your firm, split money across accounts, pay staff and other firms, and control who can spend.
---

# Business accounts and money

Your firm can hold money in one or more **accounts** — for example, separate pots for
wages, supplies, and profit. This guide covers funding them, moving money around, and
deciding who's allowed to spend. Examples use a firm called `Acme`.

## The default account

When you created your firm it got one account automatically — its **corporate
account**. The simple deposit and withdraw commands act on whichever account is the
**default**. `balance` shows the combined total of all the firm's accounts:

```text
/business deposit Acme 5000     # move your money into the firm
/business balance Acme          # what the firm is holding across all its accounts
/business withdraw Acme 1000    # take money back out
```

### Paying into a firm

`/firm deposit <firm> <amount> [memo]` is an alias for
`/firm pay into <firm> <amount> [memo]`. Anyone with the normal payment
permission can pay from their personal balance into a firm's default account;
you do not need to work for that firm. Tab completion suggests only firms you
own or work for. Type another firm's name manually to pay it. An optional memo
is recorded in the ledger. Withdrawals and account-specific deposits retain
their existing finance permissions.

## List and create accounts

See all of the firm's accounts:

```text
/business account list Acme
```

Each row shows the account's **ID**, whether it's the default, and a short **shop
code** highlighted in light blue (you'll use that to point a ChestShop at the account — see
[ChestShops for your firm](/docs/guides/chestshop-business)).

The proprietor can open accounts and choose a default. Staff need `account.create`
to open an account and `account.default` to change the default.

> [!NOTE]
> Per-action permissions such as `account.create` are being rolled out. Until the
> **Access** tab appears on your firm's page in Explorer, roles use three bundles
> instead: `ADMIN`, `FINANCIAL` and `CHESTSHOP`, and role commands refuse individual
> action names. See [Permissions and roles](/docs/concepts/permissions-and-roles#firm-roles)
> for what each bundle covers.

```text
/business account create Acme Wages
/business account setdefault Acme <accountId>
```

Use the account ID from `account list` wherever a command asks for `<accountId>`.
Give `account.alias` to staff who manage shop aliases. Give `account.archive`
only to staff trusted to close accounts and move balances to the default account.

Account display names can repeat across firms, but a firm can't open a second account
under a name it already uses (capital letters don't count as a difference). Choose a
descriptive label such as `Wages`, then use the account's numeric ID to select the right wallet.
Labels do not reserve names across players, firms or shop aliases. Shop aliases
have separate rules: clearing an old alias keeps it reserved to the same account
so old signs cannot be redirected to someone else's wallet.

## Move money to and from a specific account

```text
/business account deposit Acme <accountId> 2000
/business account withdraw Acme <accountId> 500
```

## Move money between your firm’s accounts

Use the account IDs from `/business account list <firm>`:

```text
/business account transfer Acme 42 51 1000
/business account transfer Acme 42 51 1000 July reserve funding
```

This transfers directly from account #42 to #51 without passing through your personal
balance. Both accounts must be live and linked to Acme, including any subaccounts.
You need the same finance permission and source-account spending authority as for a
withdrawal. The optional memo is saved in the transaction history. Transfers to the
same account, to another firm's account, or for more than the source balance are rejected.

## Pay people, firms and government accounts

Pay a wage from a firm account straight to a player:

```text
/business account pay player Acme <accountId> Steve 1000
```

Pay another business:

```text
/business account pay business Acme <accountId> RivalCorp 2500
```

Use `pay government` with a government account name or `pay account` with a
Treasury account number. The first example pays from Acme’s default account.
The second pays from Acme’s account #42 directly into account #87.

```text
/business pay government Acme DCGovernment 150 Permit fee
/business account pay account Acme 42 87 150 Permit fee
```

Both commands work with either source. Check the recipient number before paying,
especially when several accounts share a display name. For another account owned
by Acme, use `/business account transfer`.

> [!NOTE]
> Spending the firm's money — withdrawing or paying out — needs the **money.spend** or
> **money.authorize** permission (or being the owner). See below for how that reaches each
> account.

## Who can see and spend

Financial permissions on a role apply across all current and future firm accounts.

- Staff whose role has **`money.spend`** become **members**: they can see the account
  and its history, and spend from it.
- Staff whose role has **`money.authorize`** become members and **authorizers**. For
  payments, being an authorizer only adds something on an account set to require
  authorization, which firm accounts aren't unless server staff change it. For land
  it matters more: only authorizers can
  [buy, price or sell plots for the firm](/docs/guides/property-realty#buy-for-your-firm).
- `finance.read` grants read-only access, including Explorer statements and exports.
- For narrower in-game access, grant `finance.balance` to check individual account
  balances or `finance.history` to read transactions.
- Shop permissions alone grant no financial access. Existing individual viewer
  grants remain read-only and independent of the employee’s role.

This is kept in sync automatically whenever someone is hired, promoted, demoted or
fired, or a role's permissions change. There is no way to add or remove someone on a
single account by hand: to change what a person can do, change their role (or the
permissions on that role). You can check who currently has access:

```text
/business account members Acme <accountId>
/business account authorizers Acme <accountId>
```

> [!TIP]
> Anyone with `money.spend` or `money.authorize` can spend from all of the firm's accounts, so
> give those permissions only to roles you trust with the firm's money.

## Review the firm's spending

History for one account, or for the whole firm at once:

```text
/business account transactions Acme <accountId>
/business transactions Acme
```

## Where to go next

- Request recurring payments or capped charges with [direct debits](/docs/guides/direct-debits).
- Route shop sales into a firm account: **[ChestShops for your firm](/docs/guides/chestshop-business)**.
- The complete list: the **[Business reference](/docs/reference/business)**.
- Background on the different kinds of accounts: **[Accounts & money](/docs/concepts/accounts-and-money)**.
