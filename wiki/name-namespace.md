# Name namespace (PAR-501)

Players, firms and government accounts are meant to share one set of names, so
that a bare name in a command means one thing. Production does not meet that
yet: players, firms and government accounts share names today. The
[collision inventory](database.md#cross-kind-name-collision-inventory-par-501)
lists them.

V68 installs the database side of the rule, switched off. Nothing behaves
differently until an operator turns on a flag. An earlier attempt, V40, checked
existing names while it installed and had to be
[withdrawn](#v40-and-v41-withdrawn).

## What V68 installs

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

Leave `economy.name_namespace` off. The database side is complete, but the
plugins and the REST API do not yet report the refusal clearly on every path,
and nothing renames a firm when a player takes its name. A later change
finishes that work and says when the flag can be turned on.

Turning it on does not need the existing clashes to be fixed first: holders
that already share a name are never stopped. They do keep the bare name
ambiguous until staff fix them.

## Operating notes

- **Backups need routines and triggers.** Dump with `--routines --triggers`,
  as the [release runbook](release-runbook.md) already requires.
- **Putting the routines back.** `V68__name_claims.sql` can be run again by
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
production has such names. V68 does not look at existing names. See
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
