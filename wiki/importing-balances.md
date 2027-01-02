# Importing balances from another economy

How to move a server's player balances from EssentialsX to Treasury without
losing any. It takes one maintenance window. The tool is
[`ops/economy-import`](../ops/economy-import/README.md); EssentialsX is the only
source it reads so far.

> [!CAUTION]
> **Never run Treasury and EssentialsX together until the import has been saved
> and verified.** Doing so destroys the balances you are trying to import.

## Why the order matters

Once another plugin is the Vault economy, EssentialsX treats the `money` value
in each userdata file as a cache of that plugin's balance. Each time it builds
its balance ranking (`/baltop`, or a plugin that asks for it), it goes through
every player who has ever joined, asks Treasury for their balance, and writes the
answer over `money` in their file (`BalanceTopImpl.calculateBalanceTopMap` and
`User.updateMoneyCache` in EssentialsX).

Before the import, Treasury knows none of those players. EssentialsX asks it to
create each one, so every file ends up holding Treasury's starting balance, or
zero. This has happened to us: the real balances had to come from a backup, and
about six hours of play was lost.

The steps below prevent it three ways:

- EssentialsX is out of the plugins folder whenever Treasury runs before the import.
- The importer reads a copy of the userdata, and never writes to it.
- The copy is turned into a snapshot file before Treasury is first started.
  Nothing that happens to userdata after that can affect the import.

## What is imported

| From userdata | Into Treasury |
|---|---|
| `money` | The player's balance: one ledger entry each, issued from the `TreasuryIngest` government account. That account goes as far below zero as the total imported, which is [correct](self-hosting.md#5-how-money-enters-the-economy). |
| `last-account-name` | The player directory, so `/pay` and name lookups work before the player next joins. |
| `timestamps.login`, `timestamps.logout` | When the player was last seen. |

Worth knowing:

- **The imported balance replaces the starting balance.** Treasury will not add
  its own on top, even for a player who arrives with nothing or later spends
  everything.
- **Nobody is taxed for the time before the import.** Balance tax runs from the
  previous login, and the import leaves that empty.
- **Players in debt start at zero.** A Treasury wallet cannot go below zero.
  `extract` lists them and what they owed.
- **Government accounts need naming.** EssentialsX keeps a government's money
  under an ordinary player. Tell `extract` which ones those are; see
  [Government accounts](#government-accounts).
- **NPC and plugin accounts are not imported**, unless you name them as
  government accounts. `extract` lists those holding money.
- **A name two files claim** goes to the player seen most recently. The other
  keeps their money, and gets their name when they next join.
- Fractions of a cent are dropped.
- Homes, mail, kits and the rest stay in EssentialsX, which keeps working.

## Government accounts

Pass `--government <uuid>` to `extract` for each account that belongs to the
server or a town rather than a person. Add `=<name>` if its file holds no name,
or to change it. The import then:

- creates a government account with that name and puts the balance in it;
- redirects the old UUID to it, so plugins that pay the old account through Vault,
  by UUID or by name, reach the government account.

To find them, look at the richest accounts, at the NPC list `extract` prints, and
at the accounts named in plugin configs and Skript files. Some have no name in
their file. Essentials derives the UUID of an account that was never a player
from `NPC:` and its name in lower case, so you can test a guess:

```bash
node -e 'const b=require("crypto").createHash("md5").update("NPC:"+process.argv[1]).digest();b[6]=b[6]&15|48;b[8]=b[8]&63|128;console.log(b.toString("hex"))' government
```

Three things to settle before opening:

- **Access.** The import gives nobody access to these accounts. Grant it with
  [`/government account`](../economy-explorer/docs/admin/government-accounts.md).
- **Scripts that run `/eco give` or `/eco take` on a government name.** Treasury's
  `/eco` works on personal wallets and does not follow redirects. `take` fails,
  because that wallet is empty, and `give` puts money where nobody looks. A
  script that takes from the government and then gives to a player would create
  money. Change those scripts first: Skript's own balance effects go through
  Vault, which does follow redirects.
- **Names in configs.** Treasury's `config.yml` ships with `DCGovernment` as its
  `tax-income-account` and every `government-account`. Set them to your own, and
  check `government-account` in Realty's `taxes.yml`.

## Before the window

1. Install Node 22 and run `npm ci` in `economy-explorer` on the machine that
   will run the import. It needs to reach the economy database; it does not need
   to be the Minecraft server.
2. Create the database and prepare the plugin configs: steps 1 to 3 of
   [self-hosting](self-hosting.md). Do not put the jars in `plugins/` yet.
3. Rehearse `extract` on a recent copy of userdata. It needs no database and no
   downtime, and it finds the files that need a decision while there is time.
4. List everything that depends on EssentialsX. Those plugins will not load
   during step 4 below, which is expected.

## The window

### 1. Stop the server

With EssentialsX still in charge and no Treasury installed, turn on the
whitelist, run `/baltop force`, and note the **server total**. Stop the server
normally, so EssentialsX saves every player.

### 2. Copy userdata

Don't download the folder file by file: SFTP takes hours over that many small
files. Have the server pack it into one file first.

1. In the Pterodactyl file manager, open `plugins`, and choose **Archive** from
   the menu beside `Essentials`. This needs no shell and works with the server
   stopped.
2. Fetch the `.tar.gz` it makes straight to the machine that will run the
   import, so it doesn't pass through your own computer. For BusinessCraft, whose
   credentials are in [Infisical](../ops/dev-server/infisical.md):

   ```bash
   bash ops/dev-server/sftp.sh businesscraft copy remote:/plugins/<archive>.tar.gz . --progress
   ```

   On a server without that setup, take the address, port and user name from
   **Settings → SFTP Details** in the panel and use your panel password:
   `sftp -P <port> '<user>@<host>:/plugins/<archive>.tar.gz' .`

   Keep the file: this is the backup.
3. Unpack a working copy: `mkdir copy && tar -xzf <archive> -C copy`. The
   userdata is then in `copy/Essentials/userdata`.

Do this once during the rehearsal too, to learn how long it takes on your server.

### 3. Extract the snapshot

```bash
node ops/economy-import/import.mjs extract --userdata copy/Essentials/userdata --out balances.json \
  --missing-balance 0 --government <uuid> --government <uuid>=<name>
```

`--missing-balance` is what to give a player whose file holds no balance at all.
EssentialsX shows such a player its `starting-balance` setting; pass that amount
to match what they saw, or `0` to leave them with nothing. Without the option,
`extract` stops and lists them.

Read the report before going on:

- **Total as /baltop** should equal the total you noted. Allow for a difference
  if `npcs-in-balance-ranking` is on in the EssentialsX config.
- **Commonest balances** should look like your server. If nearly everyone holds
  the same amount and that is not your old starting balance, the files have been
  overwritten: stop, and find an older backup.

`extract` writes nothing when a file cannot be read, when a player has no
balance on file, or when nobody has any money. It says what to do in each case.

The snapshot holds names and balances, so keep it out of the repository.

### 4. Let Treasury create its tables

1. Move **every EssentialsX jar** out of `plugins/`.
2. Add the Treasury, Business, ChestShop and TreasuryAPI jars.
3. Start the server with the whitelist on. Wait for `Economy schema ready`.
4. Stop the server. Nobody should have joined, staff included: joining creates
   an account with a starting balance, and the import refuses to touch it.

### 5. Load the snapshot

Set `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME` and `DB_PASSWORD`, or keep
them in a file and use `node --env-file=<file>`. Treasury's own database user is
enough.

```bash
node ops/economy-import/import.mjs load --from balances.json            # rehearse
node ops/economy-import/import.mjs load --from balances.json --apply    # save
node ops/economy-import/import.mjs verify --from balances.json
```

The rehearsal does the whole import, checks every balance, and undoes it. With
`--apply` the same work is saved in one piece: either every player is imported
and matches the snapshot, or nothing is written. Running it twice is harmless.

If `load` says players already have an account, somebody joined or EssentialsX
was running. On a database with nothing worth keeping, empty it and repeat from
step 4. Otherwise `--skip-existing` imports everyone else and leaves those
players for you to settle with `/eco set`.

### 6. Bring EssentialsX back

1. Put the EssentialsX jars back and start the server, whitelist still on.
2. Check that `/bal`, `/pay`, `/eco` and `/baltop` are Treasury's. If not, add
   them to `disabled-commands` in the EssentialsX config.
3. Run `/essentials:baltop force` (skip this if you disabled EssentialsX's
   `baltop`). This is what caused the loss. It now copies the imported balances
   into userdata, as it should.
4. Run `verify` again, before anyone trades. Every account should still match.
5. Check a few players by hand, then open the server.

From here Treasury holds the balances and the `money` values in userdata mean
nothing. Keep the backup and the snapshot.

## If something goes wrong

Before the server opens, going back is simple: stop it, remove the four jars,
restore `plugins/Essentials` from the backup, and start it. EssentialsX is in
charge again with the balances from step 1. Empty the economy database before
the next attempt.

After players have traded on Treasury, do not go back to the old files. Correct
individual balances with `/eco`.
