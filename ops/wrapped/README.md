# Treasury Wrapped and Business Wrapped seeding script (PAR-654, PAR-657)

`/treasury wrapped` shows each player a recap of their season. Treasury does no
arithmetic for it: it shows what is stored in `treasury_wrapped`. This script is
what stores it. An operator runs it by hand, it reads a season from the economy
database, works out a recap for every eligible player, and writes one row per
player.

It writes to `treasury_wrapped` and to nothing else. Every other statement is a
`SELECT`. Without `--apply` it writes nothing at all, and sends nothing to a
language model.

The same script also builds Business Wrapped, the recap for each firm: see
[Business Wrapped](#business-wrapped-par-657) below. Everything above this heading
is about the players' recaps and applies to firms only where that section says so.

## Before you start

- Node 22, and `npm ci` run in `economy-explorer`. The script has no dependencies
  of its own and borrows the Explorer's MySQL driver.
- Migration V68 applied to the database. It creates the table and registers the
  `treasury.wrapped` flag, switched off.
- The same connection variables as the Explorer's scripts: `DB_HOST`, `DB_PORT`,
  `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`. `node --env-file=<file>` works. The
  script prints the host and database it connected to, and never the password.
- A database account that can `SELECT` from the schema is enough for every dry
  run. `--apply` also needs `INSERT`, `UPDATE` and `DELETE` on `treasury_wrapped`.
- For `captions --apply` only: `OPENAI_API_KEY` in the environment. It is read
  from the environment and nowhere else, is never printed, and is not needed by
  any other command.

## Commands

```bash
node ops/wrapped/wrapped.mjs status            # what is stored, the flag, what a build would cover
node ops/wrapped/wrapped.mjs build             # dry run: reads the season and reports
node ops/wrapped/wrapped.mjs build --apply     # stores the recaps
node ops/wrapped/wrapped.mjs captions          # dry run: how many players need lines, and the cost
node ops/wrapped/wrapped.mjs captions --apply  # asks the model and stores the lines
node ops/wrapped/wrapped.mjs show <player>     # one stored recap as text; a name or a UUID
node ops/wrapped/wrapped.mjs --help            # every option
```

`build` reads the whole season and decides, for every player, whether the stored
row is still right. It writes only the rows that changed, removes the recaps of
players who are no longer eligible, and never touches `opened_at`. Running it
twice in a row writes nothing the second time.

`captions` goes through the stored recaps that have no closing lines yet and asks
a language model for three lines each: a tagline, a highlight and a sign-off.
`build` does not need it: until `captions` has run, every recap closes with fixed
lines, and short recaps always do.

## Releasing an edition

The plan for 2026: the code and the migration deploy first, with the flag off.
The edition is seeded once to check it, seeded again on 31 December, and then
released by switching the flag on.

**First seed, once V68 is deployed (25 December).**

```bash
node ops/wrapped/wrapped.mjs status
node ops/wrapped/wrapped.mjs build --sample 5            # read the report and the five recaps
node ops/wrapped/wrapped.mjs build --apply
node ops/wrapped/wrapped.mjs captions                    # how many, and the cost
node ops/wrapped/wrapped.mjs captions --mock --sample 5  # a rehearsal with canned lines; nothing sent
node ops/wrapped/wrapped.mjs captions --apply --limit 20 --sample 20   # twenty real players; read the lines
node ops/wrapped/wrapped.mjs captions --apply            # everyone else
node ops/wrapped/wrapped.mjs show <a player you know>
```

The build report is worth reading before the first `--apply`. It lists any plugin
keys the script does not know. Their money is told as "other", which is safe but
dull, so add them to `lib/categories.mjs` if one of them matters.

If a player's recap cannot be built, the report names the player and the reason,
and the build carries on without them. Whatever is already stored for that player
is left as it is, and the command exits with status 1 so that the gap is not
missed. Every other recap is still written.

**Final seed (31 December).**

```bash
node ops/wrapped/wrapped.mjs build --apply     # rewrites what changed since the first seed
node ops/wrapped/wrapped.mjs captions --apply  # only for players whose story changed
node ops/wrapped/wrapped.mjs status
```

Then switch the flag on, from `economy-explorer`:

```bash
node scripts/feature-flags.mjs set treasury.wrapped on PAR-654
```

A season ends on the last complete UTC day, so a build on 31 December covers up
to 30 December. To include New Year's Eve, run the final seed after midnight UTC
on 1 January: the edition is still 2026, because an edition is named after the
year its last day falls in.

**After release.** Both writing commands refuse to run while the flag is on,
because players may already be reading what would be rewritten. `--allow-enabled`
overrides that. A player who comes back after the final seed, having been away
for more than 90 days, has no recap until the build is run again.

### Leaving out flows staff reversed

Sometimes money is paid out in error and an admin takes it back. Both the payout
and the reversal would otherwise count, and the player's recap would show a
spike that never really happened. `build --exclude <file>` leaves such daily
flows out as if neither had occurred: they are not in the totals, the
transaction count, the active days, the busiest or best day, the streak or the
weekday, and the standings of every other player are worked out without them.

The file is JSON, an array with one entry per account, day and plugin:

```json
[
  { "account": 12345, "day": "2026-06-01", "plugin": "examplejobs", "reason": "optional note for your own record" }
]
```

`account` is the account id, `day` an ISO day, `plugin` the plugin key of the
rollup row. Every row for that account, day and plugin is dropped, whoever it was
with. Unknown keys and duplicate entries are refused before the database is
touched. The `reason` is never printed or stored.

- **Keep the file outside the repository.** It is a local record, and the
  repository is public.
- **Pass it on every later build of the edition.** A stored recap remembers only
  that flows were left out for it (a count, nothing else). A later build without
  the file would put them back, so it reports that player as a failure, leaves
  the stored recap alone and exits with status 1.
- **A typo stops the build.** An entry that matches no row, or whose account is
  not among the players, is named by position, account, day and plugin, and
  nothing is written.
- The report says how much was left out: `Left out 2 flows for 1 player
  (--exclude): $X in, $Y out, N transactions.`

## What a recap covers

- **Who.** Players seen in the last 90 days of the season (`--eligible-days`) who
  have a personal account on which money moved during it. Players with no
  movement get no recap.
- **Accounts nobody has logged in on.** A player row can exist for someone
  Treasury has never seen log in. It is stored under a placeholder name, the 32
  hex characters of the UUID, and its last-seen date is the day the row was
  written. These are left out, and the build report says how many there were.
  The same account is never named as someone's biggest payer or payee: that line
  is dropped instead of naming the runner-up. On 24 December 2026 there were 29
  such accounts among the eligible players.
- **Which money.** The player's personal account only. A firm's money is not its
  owner's: firms have shareholders, and banks hold other people's deposits.
- **Which days.** From 1 January of the edition, or from the day the ledger
  starts if that is later. The 2026 ledger starts on 30 May, so the 2026 edition
  covers 30 May onwards, and each recap says which dates it covers.
- **Opening balances.** The balance each player carried over when the ledger
  opened is not counted as income, as a transaction or as an active day.
- **Full and short recaps.** A player with at least seven active days
  (`--full-story-days`) gets six screens. Anyone with fewer gets two, and always
  the fixed lines: there is too little in a short history to write about.
- **Personas.** The title on the last screen follows where the player's money
  came from. A title about money needs at least $1,000 of that money behind it,
  and ten times that for money that only passed between players and firms.
  Players below that are "The Minimalist" or, in their first 30 days, "New
  Arrival".
- **Rankings.** A player's standing is among the players who have a recap, and
  only a place near the top is ever mentioned: the top ten, or the top 1%.

## Closing lines and what the model is told

The model never sees a name, an id or a figure. For each player it receives a
brief made only of phrases: the persona title, how big their season was, a tone,
statements such as "wages were their biggest source of money", the type names of
items, and a list of placeholders it may use, each with a description. It writes
sentences such as `Your shops rang in {shop_sales}`, and the script fills in the
exact value afterwards.

- Every request is checked before it is sent. If the brief contains a digit, an
  id, the server's name, the player's name or the name of anyone they traded
  with, nothing is sent for that player and they keep the fixed lines. That last
  case catches players whose name is an ordinary word.
- Requests set `store: false`, so the provider keeps nothing.
- Every line that comes back is checked against that player's figures: no digit
  written by the model, only placeholders that exist, no names, no
  comparison between two figures it cannot see, nothing about "your shop" for a
  player who has none, no word that suggests real wrongdoing, a length limit once
  the figures are filled in. A rejected line gets one more request that says what
  was wrong, in fixed words. A line rejected twice is replaced by the fixed line.
- Lines belong to the story they were written for. If a later build changes what
  would be said about a player, their lines are dropped and they go back in the
  queue. If only their figures changed, the lines are kept and filled in again.
- A recap that shows any line written by the model says so on its last screen:
  "Closing lines written by AI from your totals."

The default model is `gpt-6-luna` at low reasoning effort, which is what the
approved samples were written with. `captions` prints a cost ceiling before it
does anything. A request is about 1,400 input tokens, most of them the shared
prompt, and about 60 output tokens.

## Things to know

- **Custom items are never named.** A plugin item is logged under its base
  material, so the script cannot tell it from the plain one by name. When a
  player's biggest item is a custom one, no item is named at all.
- **Banknotes are in the shop totals.** There is no reliable way to tell a traded
  banknote from any other custom paper item, so sales of them count as sales.
- **Trading partners are counted by calendar month.** The first and last month of
  a season count whole, even if the season starts or ends part-way through one.
- **Names are stored as written.** Firm names are written by players. The recap
  stores them as plain text and Treasury shows them as plain text, never as
  markup. A name longer than 60 characters is cut short with an ellipsis.
- **`built_at` is when a row last changed**, not when the script last ran.
  Treasury uses it to stop reminding players about a recap two weeks after it
  was built.
- **The driver must return JSON columns as text.** MariaDB reports a column with a
  `JSON_VALID` check as JSON, and the driver would hand it back parsed. The
  script compares and writes back the stored text, so `connect()` in
  `lib/source.mjs` asks for text, and the store refuses anything else.

## Load on the database

The reads are cut into small statements with a pause between them
(`--pause-ms`, 50 ms by default), because production's buffer pool is small and
the game is using it. Daily flows and trading partners are read 500 accounts at a
time through the primary key. The sale log is read one UTC day at a time through
`idx_cs_time` and grouped by the server. On production on 24 December 2026 one
day of the sale log took about 70 ms, and about 13,400 players were eligible.
Every statement is limited to 120 seconds.

Writes go 50 rows at a time, each batch its own statement. A run that stops
part-way is finished by running it again.

## Business Wrapped (PAR-657)

`/firm wrapped` shows the people who work at a firm a recap of the firm's season.
It is built by the same script, from the same rollups, into `business_wrapped`.
Migration V78 creates that table and registers the `business.wrapped` flag,
switched off. The script never writes `business_wrapped_opened`, where the
plugin records who has opened a recap, so building again does not remind anyone
who has already read it.

```bash
node ops/wrapped/wrapped.mjs status                       # both tables, both flags, both editions
node ops/wrapped/wrapped.mjs build --firms                # dry run
node ops/wrapped/wrapped.mjs build --firms --apply
node ops/wrapped/wrapped.mjs captions --firms             # how many firms need lines, and the cost
node ops/wrapped/wrapped.mjs captions --firms --mock --sample 5
node ops/wrapped/wrapped.mjs captions --firms --apply
node ops/wrapped/wrapped.mjs show --firm <name or id>     # one stored recap as text
```

`--firms` is accepted by `build` and `captions`; `show` takes `--firm`. Without
them every command works on players, exactly as above. The season options,
`--exclude`, `--pause-ms`, `--sample`, `--edition`, `--mock`, `--limit` and the
rest mean the same for firms. Both writing commands check `business.wrapped`,
not `treasury.wrapped`, and refuse while it is on unless `--allow-enabled` is
given.

### Which firms, and which money

- **Who.** A firm that is not archived and had an account linked to it during the
  season, on which money moved during it. A firm with nothing but the balance it
  carried over when the ledger opened gets no recap.
- **Which money.** The firm's own accounts only, and only on the days each was
  linked to it: money moved on an account after it was unlinked is not the
  firm's. Nothing of a firm's is ever added to a player's figures, or the other
  way round. Transfers between two accounts of the same firm are left out of both
  money in and money out.
- **Which days.** The same season as the players': the edition is the year of the
  last complete UTC day, and it starts on 1 January or the day the ledger starts
  (30 May 2026), whichever is later. `--exclude` applies to firm accounts; its
  `account` is the firm account's id.
- **Full and short recaps.** Seven active days (`--full-story-days`) for the full
  recap, seven screens at most; fewer gets two screens and always the fixed
  lines. Only full recaps are sent to a model. On 27 December 2026 production
  had about 4,020 firms with movement, about 1,283 of them with seven or more
  active days.
- **Standings.** Among firms that have a recap, and only a place in the top ten or
  the top one per cent is ever mentioned. Raw money in is deliberately never
  ranked, because a bank's deposits would top it. The rankings are active days,
  chest-shop sales, shop customers and money paid into employees' accounts.

### What the screens say

The voice is "your firm", spoken to whoever works there. Screens, in order, each
left out when it would be empty: the opening (dates covered, active days,
transactions, streak and busiest day), money in, money out, shops, customers and
partners, your team, and the finale with the persona.

- **Money is not told as revenue.** The rollup cannot tell an owner's deposit from
  a customer's payment, because the Business plugin logs both the same way. Money
  moving with players is labelled "Deposits and payments from players", and the
  money-in screen says that deposits by the team are not sales. Sales come from
  the ChestShop sale log, for the firm's own shop accounts, on the Shops screen.
- **Money that passes through.** Money moved through the REST API is "Automated
  payments". A firm whose money is mostly that (at least half of everything
  that moved, and at least $10,000) is "The Clearing House". On 27 December 2026
  that was 22 firms: the big banks and payment firms, but also a newspaper, two
  law firms and a party, so the wording says the money "passed through" or was
  "handled", never "bank" or "deposits". Such a firm is never told it earned the
  money, and is never offered the total as a figure for a closing line.
- **Payments with no plugin, and government payouts.** A player's payment to a
  business is sometimes logged with no plugin name. It is told exactly as the
  Business plugin's payments are. Treasury's transfers from the government to a
  firm (grants, reserve withdrawals) are "Government payments" on the money-in
  screen; money sent the other way through Treasury stays in "Everything else".
- **Customers and partners.** The biggest customer is whoever paid the firm the
  most, and the biggest supplier whoever the firm paid the most, among players and
  firms other than the firm's own accounts, its proprietor and the people who work
  or have worked there this season. A name that is not a real name (a player who
  has never logged in) is left out, and not replaced by the runner-up.
- **Your team.** Counts only: the people who work at the firm now, and how many
  of them joined this season. The money paid into employees' own accounts is
  worked out from the pair rollup, so it includes anything sent to them, not only
  wages. The proprietor is not counted as an employee for that figure.
- **Personas.** In this order: a short history is "New Venture" in the firm's first
  month and "Quiet Operator" after it; mostly bank traffic is "The Clearing
  House"; a shop with 20 sales and $1,000 behind it is "Main Street Merchant", or
  "Market Leader" in the top ten or top one per cent for shop sales; at least $1,000
  paid to employees, and a quarter of everything that went out, is "Pay Day
  Provider"; 25 or more different partners is "Well Connected"; everything else is
  "Steady Operator".

### Closing lines for firms

The same rules as the players': the model never sees a name, an id or a figure,
every line is checked, placeholders are filled in afterwards, a line rejected twice
is replaced by the fixed one, and the last screen says "Closing lines written by AI
from your firm's totals." when a model wrote any of them. The prompt is the firm's
own, so a firm's lines are never written to a player prompt and the two are never
mistaken for each other's when a build looks for stale lines. Beyond the player
checks, a line is rejected when it talks about shops for a firm with none, speaks
of profit or loss, says the reader made or earned the firm's money, speaks as "we",
calls the money that came in revenue or sales, boasts about money that only
passed through, or calls it a bank or deposits. A firm whose own name, or its biggest customer's or supplier's,
reads as an ordinary word in its brief is not sent at all and keeps the fixed lines.

### Releasing Business Wrapped

Business Wrapped does not wait for the new year. The season is the same rule as
ever: it ends on the last complete UTC day, and the edition is the year of that day.

1. Deploy migration V78 and the Business plugin with `business.wrapped` off.
2. Read what a build would do, and the recaps of a few firms you know:

   ```bash
   node ops/wrapped/wrapped.mjs status
   node ops/wrapped/wrapped.mjs build --firms --sample 8
   node ops/wrapped/wrapped.mjs build --firms --apply
   node ops/wrapped/wrapped.mjs captions --firms --mock --sample 5
   node ops/wrapped/wrapped.mjs captions --firms --apply --limit 20 --sample 20   # read the lines
   node ops/wrapped/wrapped.mjs captions --firms --apply
   node ops/wrapped/wrapped.mjs show --firm <a firm you know>
   ```

3. The build report lists plugin keys the script does not classify, told as
   "other". Add a key to `lib/firm-categories.mjs` if one matters.
4. Switch the flag on, from `economy-explorer`:

   ```bash
   node scripts/feature-flags.mjs set business.wrapped on PAR-657
   ```

After the flag is on, both writing commands refuse to run unless `--allow-enabled`
is given, because people may already be reading what would be rewritten.

### Business Wrapped in tests

`node --test ops/wrapped/test/*.test.mjs` covers firms with the fixture in
`test/firm-world.mjs`. `test/firm-integration.test.mjs` runs the firm SQL against
a migrated database the way `test/integration.test.mjs` does; run the two with
`--test-concurrency=1`, because they share a schema. The recap format is the same
v1 as the players'. `test/firm-contract.test.mjs` keeps
`business/src/test/resources/wrapped/firm-recap-samples.json` equal to what the
script produces; rewrite it with `WRAPPED_UPDATE_SAMPLES=1` and run the Business
tests.

## Tests

```bash
node --test ops/wrapped/test/*.test.mjs
```

The integration test needs a MariaDB carrying the repository's migrations and
with no players in it. It works inside one transaction and rolls it back:

```bash
WRAPPED_TEST_DB=1 DB_HOST=127.0.0.1 DB_PORT=3306 DB_NAME=economy_upgrade DB_USERNAME=root DB_PASSWORD=... \
  node --test ops/wrapped/test/integration.test.mjs
```

CI runs the unit tests in the release metadata job and the integration test in
the migrations job, against the schema the migrations have just produced.

The recap format is shared with the Treasury plugin, which cannot import this
code. The two meet in `treasury/src/test/resources/wrapped/recap-samples.json`:
real recaps built from the fixture, with the limits and styles this script works
to. `test/contract.test.mjs` fails when a change here alters any of them. Rewrite
the file, then run the Treasury tests, which parse and render every sample:

```bash
WRAPPED_UPDATE_SAMPLES=1 node --test ops/wrapped/test/contract.test.mjs
sh ./gradlew :treasury:test --tests '*WrappedRecapContractTest'
```

## The stored documents

Each row holds three JSON documents. `facts` is the figures, with the season
they were built for. `captions` is the closing lines as the model wrote them,
with placeholders, or NULL. `recap` is what Treasury shows: a version and a list
of screens, each a title and lines of styled text segments. Its format is fixed
between this script and the plugin and is described at the top of
`lib/recap.mjs`.
