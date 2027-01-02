# Economy import

Moves player balances from another economy plugin into Treasury, once.

**To run an import, follow [Importing balances](../../wiki/importing-balances.md).**
The order of its steps is what keeps the old balances safe. This page is about
the code.

```bash
node ops/economy-import/import.mjs --help
```

It needs Node 22 and `npm ci` in `economy-explorer`, whose MySQL driver and YAML
parser it borrows. It runs outside the game server on purpose: an importer inside
it can only run while the plugins that overwrite the old balances are loaded.

| File | What it does |
|---|---|
| `import.mjs` | The commands and what they print. |
| `lib/essentials.mjs` | Reads an EssentialsX userdata folder. |
| `lib/snapshot.mjs` | Decides who is imported with what, and writes and checks the snapshot file. |
| `lib/ledger.mjs` | Writes a snapshot to the database in one transaction, and compares the two. |
| `lib/money.mjs` | Amounts as whole cents. |

It writes to `accounts`, `account_balances_mat`, `account_redirects`, `economy_players`,
`ledger_txns` and `ledger_postings` directly, because Treasury is not running.
The rows are the ones Treasury writes itself. `test/contract.test.mjs` and
Treasury's `ImportedBalanceIT` fail if the two drift apart.

## Adding another source

`load` and `verify` know nothing about EssentialsX. A new source needs a reader
that returns the same users as `readUserdata` in `lib/essentials.mjs`, and an
option on `extract` to choose it. A balance the reader is unsure of must be
reported as a problem, never read as zero.

## Tests

```bash
node --test ops/economy-import/test/*.test.mjs
```

`integration.test.mjs` skips itself unless `IMPORT_TEST_DB=1` and `DB_*` name an
empty, migrated, throwaway database.
