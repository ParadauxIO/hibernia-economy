# PAR-575 firm access rollout

> **Status: living.**

[PAR-575](https://app.taskl.ie/w/paradaux/issues/PAR-575) covers Business, Treasury,
ChestShop, TreasuryAPI, Treasury REST and Economy Explorer. Player instructions
are in [Permissions and roles](../economy-explorer/docs/concepts/permissions-and-roles.md).

## Authority and compatibility

| Existing ability | Action or source | Enforcement |
| --- | --- | --- |
| Public balances, shop totals and public profiles | Public | Existing public pages and commands |
| Staff list, account list, account members and authorizers in game | Public | `/business staff list`, `/business account list`, `members` and `authorizers`, and the lists in `/firm menu <firm>`, answer any player |
| Role inspection in game, and the roster on the Explorer | Employment or ownership | Business role lists and Explorer Access |
| Hiring and rescinding offers | staff.invite, staff.rescind | Rechecked at acceptance. New hires join the lowest rank |
| Termination | staff.remove | Business staff service |
| Direct assignment and movement through the ranks | staff.assign, staff.promote, staff.demote | Any non-owner role. Check the target role before delegating this power |
| Role changes | roles.manage | Includes editing the actor's own permissions and granting every action |
| HQ and Discord | profile.hq, profile.discord | Firm commands and Business API |
| Creation, defaults and aliases, archival | account.create, account.default, account.alias, account.archive | New accounts always belong to the proprietor. Archival sweeps to the firm default |
| In-game balance and history | finance.balance, finance.history | Independent checks on game commands |
| History, statements and export | finance.read | Read-only viewer across all firm accounts |
| Spending and setting up recurring payments | money.spend | Member, includes read access |
| Treasury authorization | money.authorize | Authorizer, includes spending |
| Firm shop signs and stock | chestshop.create, chestshop.destroy, chestshop.stock | Includes automated purchases on shop terms. No general withdrawal right |
| Private sales report and export | sales.read, sales.summary, sales.export | Business sales commands and Explorer shop reports |
| Sales notification settings | sales.configure | Sales toggle |
| Receiving sale, digest and direct-debit alerts | sales.read, sales.summary, finance.read | Real-time alerts go to the proprietor and online staff holding the matching permission. In legacy mode this is decided by the same role grants as the commands, so CHESTSHOP and DEFAULT roles no longer receive sale alerts |
| Firm subscriptions | webhook.manage | Includes transaction notifications. Check on creation and before queue delivery |
| Business key issuance, transfer and disband | Proprietorship | A role name or proprietor-like metadata conveys no ownership |

The catalogue in V61 records the expansion of each bundle. Existing ADMIN roles
keep editing. Newly seeded Co-Proprietors lack roles.manage. FINANCIAL already
allowed spending. Only CHESTSHOP granted stock access. Multiple grants combine.
DEFAULT has no action. The backfill changes no ranks, employee records, balances,
key scopes or payment mandates. A former employee's old assignment stays historical.
Existing direct VIEWER grants remain independent. Old member and authorizer
snapshots on linked accounts cannot grant access. Review any discrepancy in
the report before enabling edits.

The game and REST call change_firm_role inside a transaction. The procedure
locks the firm, checks the current actor, checks the web revision if supplied
and writes history with the change. Explorer sends the linked player's identity
through the existing service-only REST client. Web platform permissions are
still required. The staff investigation override is read-only for this purpose.
A new request or command after commit reads the new grants directly. Previously
rendered pages need refreshing. A read already in flight can finish against its
earlier snapshot. The compatibility membership list can lag if a plugin fails.
The live views determine the tier during that interval.

Personal transaction requests for another account still require current member
access. Scoped business keys require the current proprietor and their existing
account or firm scope. Service and government identities remain separate.
Existing direct debits are firm mandates and continue on staff changes.
Webhook subscriptions are rechecked when a transaction is matched to them and
when a queued delivery is selected, with the switch off or on (ADT-236). A
subscription made with an API key needs that key to be unrevoked. Its owner
must still hold what creating it needed: the account's current owner for a
personal account, the current proprietor for a firm account or a key-made firm
subscription, and for an Explorer-made firm subscription the proprietor or an
employee with financial access (`webhook.manage` once the switch is on, where
the `authorized_webhook` view also checks the key's expiry and an unarchived
firm). Key expiry is not checked while the switch is off. Revoking a key,
changing a personal account's owner or a firm's proprietor also marks the
affected subscriptions inactive; a revocation made inside the Paper plugin only
stops delivery by the recheck. A delivery already in flight cannot be recalled.

## Staged rollout

All three switches start off. Treat each database separately. Merging and
deploying the builds leave the old bundles authoritative. Existing Minecraft
role commands continue to write those bundles. New assignments and Explorer
Access become available at enforcement. Granular writes require a second switch.

1. Back up V60 and rehearse the upgrade and restore on an isolated copy.
   Record active role, employee and grant counts. Check migration time and
   lock waits with representative data. The synthetic rehearsal in
   `economy-flyway/scripts/test-firm-access.sh` takes MariaDB client arguments
   for an empty V60 test schema. Never run it against player data.
2. Deploy compatible Explorer and REST builds. They can run against V60 while
   waiting for Treasury startup. Check account views, webhook dispatch and
   the existing role commands. Deploy Treasury, Business, ChestShop and
   TreasuryAPI together. Verify Flyway through V63, view and trigger creation,
   and procedure execution rights for Business and REST. Confirm every
   server, worker and reader has upgraded before changing flags.
3. Confirm V63 and the Business build with the five-second query timeout are
   installed. Run `SET STATEMENT max_statement_time=5 FOR SELECT COUNT(*) FROM firm_permission_drift`
   once in MariaDB. If it times out, leave shadow off and investigate the plan.
   Enable only `business.permissions.shadow`. Business logs a difference count
   and elapsed milliseconds on each recovery pass, normally once per minute.
   If a comparison fails, the pass continues with membership recovery. A
   timeout or missing sample provides no evidence of agreement. Disable
   shadow if comparisons time out or interfere with normal workloads. Run [the report](../ops/firm-access-report.sql) privately. Compare
   the frozen expansion and counts to the baseline. Review existing ADMIN
   editors, custom combinations and owner rows. The second result compares
   current bundle expansions and stored Treasury tiers to candidate grants.
   V63 excludes archived accounts in both directions. Removed firm links on
   live accounts still surface stale member and authorizer grants.
   Check discrepancies against actual employment before using account sync.
   The comparison covers grants and projections. Independently exercise
   commands, keys and webhooks on staging. Observe at least 24–48 hours of
   normal traffic. Investigate missing samples, errors, increased latency
   and every unexplained difference before proceeding.
4. Leave `business.role_edits` off. Enable `business.permissions.enabled`.
   Shadow logging stops. Role changes pause and Access opens read-only.
   Verify owner and staff reads, payments, stock, revoked personal keys,
   continuing firm mandates and pending webhooks. Check the report's final
   result against expected access. Observe a normal traffic cycle. To revert
   during this phase, turn enforcement off and verify legacy reads and writes.
5. Turn shadow off. Enable `business.role_edits` only after accepting the
   rollback boundary below. On a disposable firm, grant finance.read in
   Explorer. Verify history works and payment fails. Add and revoke money.spend
   in game and refresh the same session. Check self-edit, direct assignment,
   occupied-role deletion, concurrent tabs, audit history and response time.
   Keep the legacy schema until a separate reviewed cleanup.

## Interrupted rollout

On migration failure, pause writers and inspect Flyway history and
`firm_access_cutover`. Version 1 records the frozen snapshot and backfill.
Resolve the cause before following failed-migration recovery. Repeating the
migration skips the committed backfill. Never remove the markers.

**Opening edits can make rollback irreversible immediately.** A granular
save or creation of a firm with granular defaults records version 2. The
database then rejects disabling or deleting the enforcement flag to protect
revocations. Pause `business.role_edits`, keep enforcement on and roll forward
with compatible binaries. New firms continue using granular defaults during
a subsequent pause. Legacy differences after edits are expected. Never restore
an older grant snapshot over newer changes. Check history before retrying a
save whose response was lost.
