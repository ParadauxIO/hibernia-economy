# Name namespace (PAR-501)

Players, firms and government accounts are meant to share one set of names, so
that a bare name in a command means one thing. Production does not meet that
yet: players, firms and government accounts share names today. The
[collision inventory](database.md#cross-kind-name-collision-inventory-par-501)
lists them.

V69 installs the database side of the rule, switched off. Nothing behaves
differently until an operator turns on a flag. An earlier attempt, V40, checked
existing names while it installed and had to be
[withdrawn](#v40-and-v41-withdrawn).

## What V69 installs

| Object | Purpose |
|---|---|
| `name_claims` | One row per name: the player, firm or government account that holds it. Starts empty. |
| `name_claim_events` | A log of writes that met a name somebody else holds. Starts empty. |
| Flag `economy.name_claims` | Record claims and log clashes. Refuses nothing. Off. |
| Flag `economy.name_namespace` | Also refuse a firm or government account that takes a held name. Has no effect unless `economy.name_claims` is on. Off. |
| `name_claim_take`, `name_claim_drop` | Procedures that the triggers call while `economy.name_claims` is on. |
| Nine `name_claims_*` triggers | `AFTER INSERT`, `UPDATE` and `DELETE` on `economy_players`, `firm` and `accounts`. |

The migration reads no existing row and changes none, so it installs on
whatever names the database holds. While `economy.name_claims` is off:

- A payment does not reach the triggers at all. It writes to the ledger tables,
  not to `economy_players`, `firm` or `accounts`.
- A write that leaves the name alone (a login, a change of owner, an archive,
  any personal or business account) ends in the trigger without reading
  anything.
- A write that changes a player, firm or government account name reads the
  flag row and stops.
- Neither procedure is called. Name writes keep working even if the procedures
  or the two tables are missing, for example after a restore without routines.

`NameClaimsIT.WithTheFlagsOff` holds those three statements to account.

## Who holds a name

- A player: `economy_players.current_name`, unless it is blank or the
  placeholder (the player's own UUID in hex).
- A firm while its name is reserved: every firm except one that is both
  disbanded and released (`firm.reserved_display_name`).
- A `GOVERNMENT` account with a label, archived or not.

Personal, business and plugin account labels and shop aliases are outside the
namespace.

Names compare the way those tables already compare their own
(`utf8mb4_unicode_ci`). `Zoe`, `ZOE`, `Zoë` and `Zoe ` (trailing space) are one
name. ` Zoe` (leading space) and `Zo-e` are different names.

## The rules

The rules are the same in both modes. The modes differ only in what happens to
a firm or government account that asks for a held name.

| Who asks for the name | Who holds it | Recording | Enforcing |
|---|---|---|---|
| Player | Firm | The player takes the claim. Logged as `DISPLACED`. | The same. The firm has to be renamed. |
| Player | Government account | The account keeps the claim. Logged as `KEPT`. | The same. Staff decide what to do. |
| Firm or government account | Anyone else | The write succeeds. Logged as `WOULD_REFUSE`. | The write fails. |

A player is never refused, because the server cannot stop a Minecraft account
arriving with a name. Two firms cannot share a reserved name and two players
cannot share a name; the existing unique indexes already see to that.

Only gaining a name is checked. A firm that already shares its name with a
player can still move its headquarters, be disbanded, or be renamed to a free
name. It is refused only if it later asks for a held name.

A refused write fails with SQLSTATE `45000`, error 1644 and the message
`GLOBAL_NAME_CONFLICT: name held by <KIND> <id>`. `NameReservationErrors` in
`common` recognises it.

`name_claims` is filled as names are written, not by a backfill, so a missing
row proves nothing. Before a claim stands, `name_claim_take` looks the name up
in `economy_players`, `accounts` and `firm` through their existing indexes.
That finds holders written before recording started. A claim whose holder has
since given the name up (it was renamed while recording was off) passes to the
next holder that asks. `name_key` keeps the spelling of whoever first wrote the
row; read the current spelling from the holder's own table.

## Recording

Recording is the rehearsal for enforcement. The same triggers, procedures and
row locks run, and nothing is refused.

```sh
node scripts/feature-flags.mjs set economy.name_claims on PAR-501
```

The triggers read the flag row themselves, so a change applies to the next
write rather than after the applications' five-second refresh. A transaction
that was already open keeps the value it started with.

Check what enforcement would have done:

```sql
SELECT outcome, COUNT(*) FROM name_claim_events GROUP BY outcome;
SELECT * FROM name_claim_events ORDER BY event_id DESC LIMIT 50;
```

| Outcome | Meaning | What to do |
|---|---|---|
| `WOULD_REFUSE` | A firm or government account took a held name. Enforcement would have failed that command. | Find out which command it was before enforcing. |
| `DISPLACED` | A player arrived with, or changed to, a firm's name. | Rename the firm in Explorer (**Admin → Firms**). |
| `KEPT` | A player arrived with, or changed to, a government account's name. | Staff decide; the bare name stays ambiguous until they do. |

To stop, set the flag off. Rows already in `name_claims` stay and do no harm:
every claim is checked against its holder's own row before it counts.

`name_claim_events` is not pruned.

## Enforcing

Enforcing means both `economy.name_claims` and `economy.name_namespace` are
on. The database reads the two flags on every write that changes a name, so
refusals start with the next write. Treasury and Business read them from the
flag snapshot that they refresh every five seconds, so the plugin behaviour
below follows within that time. The REST API reads neither flag. It reports
what the database refuses.

What changes when enforcing:

- **Refusals.** A firm or government account that asks for a held name is
  refused. The player sees `That name is a player's name.`,
  `That name is a firm's name.` or `That name is a government account's name.`,
  followed by `Choose another name or ask an administrator.` The REST API
  answers 409 `NAME_RESERVED` with the same sentence. A refused firm creation
  leaves no firm and no account behind. One case keeps its older wording:
  `/gov account create` with a player's name is stopped by a check in Treasury
  that runs whatever the flags say, and it answers
  `A government account named <name> already exists.`
- **A player takes a firm's name.** The player is never refused. The firm keeps
  the name until Business renames it, which it does within about a minute.
  The new name is `<name>-Firm`, or `<name>-Firm-<firm id>` if the first is
  held by a player, a firm or a government account. If both are held, Business
  logs one warning for that firm per server start and leaves it for staff.
- **A disbanded firm** that holds the name has its name released, if the disband
  finished (no linked accounts). A disband that did not finish is left for
  staff, with one warning in the log per server start.
- **The proprietor is told.** Online members of the firm get a message when the
  rename happens. The proprietor gets it again each time they join, for seven
  days after the player took the name.
- **Corporate account labels follow the firm.** A firm's first account is
  labelled `<name> Corporate Account`, or `<name> Corporate Account (<firm id>)`.
  A rename, by `/firm admin rename` or by the sweep, relabels those two forms to
  the new name. A label anyone chose themselves is left alone. If the relabel
  fails, the rename stands and Business logs a warning. For a firm the sweep
  renamed, a later run repairs the label, until the displacement is 30 days
  old.
- **Label lookups stop guessing.** A bare name, or `<name> Corporate Account`,
  used to point at a business account now resolves only if exactly one active
  business account has that label. With two, the lookup finds nothing.
- **A linked legacy account leaves its government account's name alone.** Some
  government accounts began as a Minecraft account of the same name. Staff link
  that Minecraft account to the government account with an account redirect.
  From then on, a login under the account's name does not give the player
  record that name. A record that already has the name keeps it until staff
  retire it, which leaves the record with no name. A retired record stays
  retired. A record with an older name loses that name and gains none. Nothing
  is written to `name_claim_events`. A redirect to an account with a different
  name or of another type changes nothing, and neither does a login under any
  other name. `/pay` and `/gov payout` also ask the server's own player cache,
  which this rule does not touch. While that cache knows a player by the name,
  both commands still answer that the name is ambiguous.
- **Government accounts Treasury creates itself.** Treasury creates a few
  government accounts when they are missing: starting balances, tax income and
  fines at start-up, and others on first use. An account that already exists
  is not affected. A missing one whose configured name is held by a player or a
  firm cannot be created. At start-up the server then stops, as it does for any
  start-up failure. On first use the operation fails. Both log
  `Cannot create government account '<name>': ...`. Change the name in the
  configuration, or rename the holder.

### What is not renamed automatically

- Clashes that existed before enforcement was switched on. The sweep handles
  only displacements logged after the switch-on and within the last 30 days.
  Staff fix the rest with the admin Names page.
- A government account and a player that share a name. The account keeps the
  claim (`KEPT`). The bare name stays ambiguous until staff decide. Where the
  player is the legacy Minecraft account behind the government account, staff
  link the two and retire the player's name. The login rule above then keeps
  it retired.
- A firm whose disband is incomplete, and a firm for which both replacement
  names are held.

### Order of switching on

1. Run the plugins from this change on every server, and deploy the REST API.
2. Turn on `economy.name_claims`. Check `name_claim_events` as under
   [Recording](#recording) for a few minutes, so that a write enforcement
   would refuse, such as a government account named in a configuration file,
   shows up before it fails.
3. Turn on `economy.name_namespace`. From then on no new clash can be made.
4. Fix the clashes that already exist, with the admin Names page.

Turn enforcement on before the cleanup, not after it. Holders that already
share a name are never stopped and the sweep leaves them alone, so enforcing
does not need the cleanup done first. Cleaning up first leaves new clashes
appearing until enforcement starts, and the list has to be worked through again.
With enforcement on, the Names page list only gets shorter.

### Turning it off

Set either flag off. The database stops refusing on the next write. The plugins
return to today's behaviour within the flags' five-second refresh: no sweep, no
relabel, no notice, and label lookups pick as they did before. Firms that were
already renamed keep their new names. A linked legacy account whose name was
retired takes the name again the next time it joins.

## Operating notes

- **Backups need routines and triggers.** Dump with `--routines --triggers`,
  as the [release runbook](release-runbook.md) already requires.
- **Putting the routines back.** `V69__name_claims.sql` can be run again by
  hand with the `mariadb` client. It recreates the procedures and triggers,
  leaves both tables and their rows alone, and does not change either flag.
- **If a procedure is missing while recording is on**, a write that changes a
  name fails with `PROCEDURE ... does not exist`. Logins that do not change a
  name still work. Set `economy.name_claims` off, run the script again, then
  set it back on.
- **Do not drop `name_claims` or `name_claim_events` while recording is on.**
  Set the flag off first.
- **Cost.** With the flag off, a trigger compares the old and new name and
  reads nothing unless the name changed. With it on, a write that changes a
  name does a few indexed lookups and locks one `name_claims` row until its
  transaction ends. Two transactions that want the same name wait for each
  other there.
- **Deadlocks.** If one holder gives a name up at the same moment another
  asks for it, MariaDB can roll one of the two transactions back with a
  deadlock error (1213). Nothing is half-applied, and the command works when
  it is run again.

## V40 and V41: withdrawn

V40 (global name reservations) and its dependent V41 (sole-claim owner changes)
have been withdrawn from the Flyway migration set. They were deployed only to
staging. Versions 40 and 41 remain retired; V42 keeps its existing version and
checksum. Copies of the withdrawn SQL exist only as test fixtures, outside
Flyway's resource locations: the migration guard's tests rebuild their bases from
them, and the upgrade test replays V40 over its dirty-data seed to prove it is
still refused.

V40 failed because it refused to install while existing names clashed, and
production has such names. V69 does not look at existing names. See
[Migrations must be safe to merge](database.md#migrations-must-be-safe-to-merge).

Existing per-table constraints are unchanged: player names, reserved firm names,
shop aliases and SYSTEM routing keys keep their own uniqueness rules. Ambiguous
player/government name lookups return `AMBIGUOUS_NAME`; explicit UUID lookups
remain available. V42 still preserves SYSTEM routing identity across
display-label changes.

### Staging rebuild

Before using this revision on a staging database that applied V40, stop its
writers and rebuild from a backup taken before V40 was applied, then run the
remaining migrations and install the matching application bundle. Confirm the
restored backup contains no V40/V41 history or global-name triggers, routines or
reservation tables. Verify original SYSTEM routing keys, wallet IDs, balances and
money invariants before reopening staging. A backup made after V40 does not
remove these objects.

Do not delete Flyway history rows or run `repair` to make the existing V40 schema
appear compatible: neither operation removes its enforcement. No production
database needs rollback because V40 was never deployed there.

The migration guard permits only this exact historical withdrawal. Upgrade
rehearsals omit V40/V41 from the disposable base archive to model a restored
database; they do not claim to upgrade a database that already applied them.
