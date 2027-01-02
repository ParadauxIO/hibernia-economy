# Self-hosting

This page takes you from an empty MariaDB and a Paper server to a working
economy: the database, the four plugins, the first start, how money first
enters the ledger, and the optional REST API and Explorer. It is for a network
running its own copy. Day-to-day operation is covered by the
[admin documentation](../economy-explorer/docs/admin/index.md) (served at
`/docs/admin` on an Explorer).

Every default in the shipped configs is DemocracyCraft's. Read
[Defaults to change](#defaults-to-change) before the first start.

## What you run

| Piece | Required? | What it is |
|---|---|---|
| MariaDB | Yes | One database holds the whole economy. |
| Treasury, Business, ChestShop, TreasuryAPI | Yes, all four | The Paper plugins. Treasury refuses to start unless all four are installed at the same version. |
| Vault | Recommended | Treasury registers itself as the Vault economy, so other plugins can use it. |
| LuckPerms | Recommended | Needed for salaries and for syncing Explorer roles from in-game groups. |
| Realty | Optional | Property and land. It has its own database; see [Realty configuration](../economy-explorer/docs/admin/config-realty.md). |
| `treasury-rest-api` | Optional | The HTTP API. Needed for API keys, webhooks and the Explorer's admin actions. |
| `economy-explorer` | Optional | The public website and the `/docs` user guide. Needs an OpenID Connect provider (Keycloak) for sign-in. |

Versions:

- **Paper 26.3** and **Java 25**.
- **MariaDB 10.6 or later**; CI tests on 10.11, and the plugin and REST API suites
  also passed on 11.8 (2027-01-02). MySQL is not supported: the
  migrations use MariaDB-only syntax such as `CREATE OR REPLACE TRIGGER`.
- **Node.js** for the Explorer if you run it outside Docker. CI builds with
  Node 22; the Docker image uses Node 26.

## 1. Prepare the database

Create the database yourself; nothing else will:

```sql
CREATE DATABASE economy CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
```

Treasury applies the schema migrations itself on every start (see
[step 4](#4-first-start)). The user that runs them needs these privileges:

```sql
CREATE USER 'economy_migrate'@'%' IDENTIFIED BY '<password>';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES,
      CREATE VIEW, SHOW VIEW, TRIGGER, CREATE ROUTINE, ALTER ROUTINE, EXECUTE
  ON economy.* TO 'economy_migrate'@'%';
```

The application users (Treasury, Business, ChestShop, TreasuryAPI, the REST
API and the Explorer) need `SELECT, INSERT, UPDATE, DELETE, EXECUTE ON economy.*`.
`EXECUTE` is needed because Business and the REST API call stored routines. You
can use one user for both jobs. Treasury migrates with its application
credentials unless you set `database.migrations.username` and `.password`.

> [!IMPORTANT]
> If the server has binary logging on (it does if it replicates or keeps
> binlogs for point-in-time recovery), the first migration fails with error
> 1419 ("You do not have the SUPER privilege and binary logging is enabled")
> because it creates two functions. Either set
> `log_bin_trust_function_creators = 1` in the server config, or run the
> first start with a user that has `SUPER`. With the grants above and that
> setting, all migrations applied to an empty MariaDB 10.11 with binary
> logging on (tested 2026-12-27).

If the database already has tables from an older economy, don't point
Treasury at it. Its migrator never baselines an existing schema. Start from
an empty database and bring old data across as described in
[Coming from another economy plugin](#coming-from-another-economy-plugin).

## 2. Install the plugins

Download the jars from the newest
[release](https://github.com/ParadauxIO/hibernia-economy/releases): `treasury-`,
`business-`, `chestshop-` and `treasury-api-plugin-<version>.jar`. Take all four
from the same release; the `treasury-api` and `business-api` jars in a release
are libraries for developers, not plugins. To build them yourself, see the
[README](../README.md#building-the-plugins).

Put them in `plugins/` with Vault and LuckPerms. The load order follows from
`plugin.yml`: Business and ChestShop depend on Treasury, and TreasuryAPI
depends on Treasury and Business.

ChestShop here is a fork of ChestShop-3. Remove any other ChestShop jar.

## 3. Configure before the first start

Start the server once to generate the config files, or copy them from the
source tree (`treasury/src/main/resources/config.yml` and its siblings), then
edit them with the server stopped.

**Treasury** (`plugins/Treasury/config.yml`):

- `database.*`: host, port, database name, username and password. Treasury
  refuses to start while the password is still `CHANGE_ME` or `password`.
- `economy.format`, `economy.currency-name`: your currency. For a symbol after
  the amount, quote it in the pattern: `"#,##0.00'kr'"` gives 1,234.50kr. Set the
  same symbol for the REST API (`TREASURY_CURRENCY_SYMBOL`) and the Explorer
  (`CURRENCY_SYMBOL`), written there as `{amount}kr`.
- `economy.starting-balance`: what each new player is given (default 10000;
  0 gives nothing).
- `government.*`: the names of the three accounts Treasury creates at startup
  (see [step 5](#5-how-money-enters-the-economy)). Choose these now: renaming
  one later leaves the old account behind with its history and balance.
- Every `government-account` under `tax.balance`, `tax.source-income-tax` and
  `salaries` should name your tax-income account. They default to
  `DCGovernment`; if that account doesn't exist, taxes fall back to the
  tax-income account with a warning and **salaries are not paid at all**.
- `salaries`: on by default, with DemocracyCraft's LuckPerms groups and
  amounts. Replace the table or set `salaries.enabled: false`.

**Business** (`plugins/Business/config.yml`): `database.*`, and
`tax.balance.government-account` to your tax-income account.

**ChestShop** (`plugins/ChestShop/config.yml`) has no database settings: it
moves all money through Treasury. Add your renamed starting-balances and fines
accounts to `GOVERNMENT_SHOP_BLOCKED_ACCOUNTS`. That list stops anyone running
a shop as an account that creates money.

**TreasuryAPI** (`plugins/TreasuryAPI/config.yml`): `database.*` (it ships with
`root`/`password`, which it refuses), and `api.jwt-secret` if you will run the
REST API (see [step 6](#6-rest-api-optional)). Each value can come from an
environment variable instead; see
[service configuration](../economy-explorer/docs/admin/config-services.md#treasuryapi-plugin).

Treasury, Business and TreasuryAPI point at the same database. The full list of settings is in
[plugin configuration](../economy-explorer/docs/admin/configuration.md).

## 4. First start

On start, Treasury:

1. Checks that Treasury, Business, ChestShop and TreasuryAPI are installed at
   the same version. If not, it names each mismatch and stops the server.
2. Applies any pending migrations and logs
   `Economy schema ready: N migration(s) applied.` On an empty database that
   is every migration. If one fails, the server stops, so read the first error.
3. Creates the starting-balances, tax-income and fines accounts if they don't
   exist, and logs their names.
4. Registers as the Vault economy at the highest priority, replacing any other
   provider. Without Vault it logs `Vault not found` and carries on.

Any startup failure in Treasury shuts the server down rather than letting it
run without the economy.

Then check:

- Business, ChestShop and TreasuryAPI are enabled, with no database errors in
  the log.
- `/balance` shows your starting balance when you join.
- `/eco give <you> 1` works from the console.
- `/tax status` shows the tax cycles you expect.

An older jar refuses a database migrated by a newer one. Once you've started
a release, roll back by restoring a database backup, not by swapping jars. See
[release and recovery](../economy-explorer/docs/admin/release-and-recovery.md).

## 5. How money enters the economy

Treasury is a double-entry ledger: every transfer takes from one account and
gives to another, so the sum of all balances is always zero. Money "appears"
when it is taken from an account that is allowed to go negative. These
accounts go negative as the economy grows, and that is correct. The size of
your money supply is how far below zero they are.

| Account | Created | What it does |
|---|---|---|
| starting-balances (`government.starting-balances-account`) | At startup | Pays each new player's starting balance. |
| tax-income (`government.tax-income-account`, default `DCGovernment`) | At startup | Receives taxes; pays salaries. Can go negative. |
| fines (`government.fines-account`) | At startup | Receives fines. |
| `Eco` | On the first `/eco` command | `/eco give` takes from it, `/eco take` returns to it. The name is fixed. |
| One SYSTEM account per plugin that pays through Vault | On that plugin's first Vault deposit or withdrawal | A Vault deposit (a jobs plugin paying a player, say) takes from it; a withdrawal gives to it. |
| `ChestShop System` | When ChestShop hooks into Treasury | Admin shops buy and sell against it. |

Nothing else needs seeding:

- **Players** get a personal account on first join, paid the configured
  starting balance once. Someone who has played on the server before and already has
  an account is not paid it, even at zero. Players who have never joined can't be looked up by
  name.
- **Other government accounts** (departments, a central bank) are created in
  game with `/government account create <name>`. Fund one with
  `/eco give <name> <amount>`, or let taxes fill it. See
  [government account access](../economy-explorer/docs/admin/government-accounts.md).
- **Feature flags**: every flag starts off. Leave them off until you've read
  [release feature flags](feature-flags.md); they gate newer features.

## Coming from another economy plugin

From EssentialsX, follow [Importing balances](importing-balances.md) **before**
Treasury and EssentialsX ever run together. Started in the wrong order,
EssentialsX overwrites the balances in its own files.

There is no importer for other plugins. You can:

- Set balances by hand once players have joined: `/eco set <player> <amount>`, then the same command with `confirm` on the end
  from the console, scripted over RCON for many players. Each one is an `Eco`
  transfer with a full audit trail.
- Add a source to [`ops/economy-import`](../ops/economy-import/README.md#adding-another-source).
- Write a provider for Treasury's `IngestApi` (in the `treasury-api` jar) and
  run it with `/treasury admin ingest <source>`. The command finds a
  registered provider for that source; none ship with this repository.

Old ChestShop-3 shops can be imported with `/chestshop importlegacy`; see
[shop registry backfill](shop-registry-backfill.md).

## 6. REST API (optional)

The REST API is a Spring Boot service. Build it with
`./gradlew :treasury-rest-api:bootJar` and run the jar, or build the image from
`treasury-rest-api/Dockerfile` (the comment at its top shows how).

Required environment, from
[`treasury-rest-api/.env.example`](../treasury-rest-api/.env.example):

- `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`: the same economy database.
- `JWT_SECRET`: generate one with `echo "base64:$(openssl rand -base64 48)"`
  and set the **same** value as `api.jwt-secret` in the TreasuryAPI plugin.
  The plugin issues API keys and the REST API checks them with this secret;
  both refuse a placeholder or short secret.

Redis is optional. Without it, rate limits and webhook delivery work within a
single process, which is fine for one instance.

Players then issue keys in game; see the
[API guide](../economy-explorer/docs/guides/api.md).

## 7. Explorer (optional)

Build the image from `economy-explorer/Dockerfile`, or run `npm ci`,
`npm run build` and `npm start` in `economy-explorer/`. Configure it from
[`economy-explorer/.env.example`](../economy-explorer/.env.example); the
uncommented variables are required:

- `DB_*`: the economy database.
- `AUTH_KEYCLOAK_ISSUER`, `AUTH_KEYCLOAK_ID`, `AUTH_KEYCLOAK_SECRET`,
  `AUTH_SECRET`, `AUTH_URL`: sign-in. Your Keycloak realm's ID token must carry
  `minecraft_uuid` and `minecraft_name` claims; see
  [password recovery](password-recovery.md) and
  [access and credentials](../economy-explorer/docs/admin/access-and-credentials.md)
  for the realm setup.
- `TENANT`: a short name for your server, used to keep cache keys apart.
- The branding variables (server name, address, map URL, emblem) all default
  to DemocracyCraft's.

Public pages work with only those. For the admin back office, also set
`TREASURY_API_BASE_URL` and `TREASURY_ADMIN_TOKEN`. That token is a SERVICE key,
which nothing in game can issue. Mint it with
[`economy-explorer/scripts/mint-service-token.mjs`](../economy-explorer/scripts/mint-service-token.mjs);
its header comment walks through creating the first one.

To make yourself an Explorer admin, sign in to the Explorer, link your
Minecraft account with `/treasuryapi ui link` in game, then run
`/treasuryapi ui user add admin <player>` from the console. Add a second admin
so you can't lock yourself out.

## 8. Before you open

Work through the checks in the
[operator runbook](../economy-explorer/docs/admin/operator-runbook.md#before-opening-a-new-or-restored-tenant):
a small transfer, a firm, a shop buy and sell, and the Explorer pages you use.
Then set up database backups and test a restore before players arrive.

## Defaults to change

| Where | Default | Change it to |
|---|---|---|
| Treasury `economy.currency-name`, `economy.format` | Redmont Dollar, `$#,##0.00` | Your currency. |
| Treasury `government.tax-income-account` and every `government-account` in Treasury and Business | `DCGovernment` | Your tax-income account. |
| Treasury `salaries` | DemocracyCraft's group table, enabled | Your groups, or `enabled: false`. |
| Treasury `tasklie.*`, `bytebin.*` | DemocracyCraft's reporting and paste server | Leave `tasklie.enabled: false`; point `bytebin` at your own paste server or leave it. |
| ChestShop `GOVERNMENT_SHOP_BLOCKED_ACCOUNTS` | `starting-balances`, `GovernmentFines`, `TreasuryIngest` | Your starting-balances and fines account names. |
| TreasuryAPI `keycloak.*` | `auth.paradaux.io`, realm `minecraft`, disabled | Your Keycloak, if you enable it. |
| Explorer `AUTH_KEYCLOAK_*`, `TENANT`, branding variables | DemocracyCraft | Your values. |

The deployment tooling under `ops/dev-server`, `ops/plugin-deploy` and
`.github/workflows` is DemocracyCraft's own and isn't needed to self-host.
