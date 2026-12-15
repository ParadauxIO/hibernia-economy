# PAR-575 firm access rollout

[PAR-575](https://app.taskl.ie/w/paradaux/issues/PAR-575) covers Business, Treasury,
ChestShop, TreasuryAPI, Treasury REST and Economy Explorer. Player instructions
are in [Permissions and roles](../economy-explorer/docs/concepts/permissions-and-roles.md).

## Authority and compatibility

| Existing ability | Action or source | Enforcement |
| --- | --- | --- |
| Public balances, shop totals and public profiles | Public | Existing public pages and commands |
| Roster and role inspection | Employment or ownership | Business role lists and Explorer Access |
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
Pending webhook deliveries recheck authority on selection. A delivery already
in flight cannot be recalled.

## Cutover

1. Rehearse on an isolated copy with V60. Preserve a database backup. The
   synthetic test in `economy-flyway/scripts/test-firm-access.sh` takes MariaDB
   client arguments for an empty V60 test schema. Never run it on a live schema.
2. Drain game servers, REST, dispatchers and Explorer before applying V61–62.
   This requires a coordinated maintenance window. Older enum readers cannot
   interpret the expanded grants. Keep the old binaries offline even while the
   role editor flag is off. Ensure the migrator can create views and routines,
   and Business and REST can execute the procedure.
3. Apply Flyway and validate both versions. Run
   [the report](../ops/firm-access-report.sql) in a restricted database session.
   Keep the output private. Compare role and employee counts with the preflight
   snapshot. Review OWNER rows, custom combinations and every roles.manage grant.
   Check the second result for membership drift. A read-only tier needs no
   physical membership row. Use the existing firm account sync or the periodic
   reconciliation job to repair stale projections. Run the report again.
4. Start the compatible builds together. Keep the site and game in maintenance
   until reads, owner exceptions, the sales link and edit denial work. Check
   the Explorer service URL and acting-player forwarding. Enable
   `business.role_edits` in release flags only after all consumers are upgraded.
5. On a disposable firm, grant finance.read in Explorer. Verify a new game
   command can read history and cannot pay. Add and revoke money.spend in game
   and refresh the existing web session. Time each change from commit to first
   subsequent request. Check shop stock, hiring, self-edit, direct assignment,
   an occupied-role deletion, concurrent tabs and the audit history. Confirm
   there are no unexpected differences in the report before reopening traffic.

## Interrupted rollout

Keep consumers offline on migration failure. Inspect Flyway history and
`firm_access_cutover`. The conversion, frozen report and marker commit together.
After resolving the cause, follow normal failed-migration recovery and rerun
the unchanged scripts. Do not remove the marker or reactivate old grants.
A repeat skips the backfill, including when someone has since revoked a grant.
On a later application failure disable role edits, drain incompatible consumers,
keep the new schema and roll forward with compatible binaries. Never restore an
older permissions snapshot over newer revocations. If a response was lost,
check history and the current role before retrying.
