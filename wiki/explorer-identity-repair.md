# Explorer identity repair before V64

Schedule a maintenance window **before releasing the plugin**. Treasury runs Flyway
at startup. An unreconciled database with duplicate players will reject V64.
Run the following separately on every existing tenant, including ones without
duplicates. A single legacy row can also break recovery. Empty installs can apply
the migration directly.

## Prepare and rehearse

1. Rehearse on an isolated V63 snapshot. Check that the target realm is the one
   used for this tenant's sign-in. Use a confidential client with read access to
   the complete user inventory and user count. A restricted view could misclassify
   logins. Verify the total independently in Keycloak. Use a trusted DB connection
   inside the deployment network or a secure tunnel.
2. In `economy-explorer`, install the locked dependencies with `npm ci`. Supply
   `DB_HOST`, `DB_PORT`, `DB_USERNAME`, `DB_PASSWORD`, `DB_NAME`,
   `AUTH_KEYCLOAK_ISSUER`, `RECONCILE_CLIENT_ID` and `RECONCILE_CLIENT_SECRET`
   through the environment. Set `RECONCILE_REALM_URL` independently to the
   public issuer URL from the reviewed tenant configuration. The tool checks
   it against Explorer’s configured issuer before sending credentials.
   The maintenance DB user needs SELECT, CREATE,
   INSERT and DELETE. Keep secrets out of command arguments and logs.
3. Run `node scripts/reconcile-identities.mjs` without arguments. Compare the
   aggregate counts against an independent inventory. The digest covers the
   target, sorted original rows and their classifications. A count mismatch,
   missing pages, overlapping IDs, zero matches on a populated site or unexpected
   results require investigation before proceeding.
4. Stop all Explorer instances and in-game link/recovery handlers. Freeze realm
   registration, deletion and identity edits during the cutover. Back up the DB
   separately and confirm the snapshot can be restored. Check that the active
   identity table uses InnoDB. Repeat the dry run while writes are stopped.

## Apply with writers stopped

1. Set `RECONCILE_EXPECTED_USERS` to the independently verified realm user count.
   Review the counts and run `node scripts/reconcile-identities.mjs --apply <digest>`
   with the exact dry-run digest. The tool reads the realm again, locks and checks
   the rows, copies all of them to `explorer_identity_backup_v63`, reserves both
   sides of conflicts in `explorer_identity_review`, then removes held and unmatched
   links from active use in one transaction. It refuses to overwrite an existing
   backup. Protect both tables like the original and retain the backup through
   the rollback window under the site's access and retention policy.
2. Verify active count equals `keep`, review count equals `review`, and the backup
   count equals `keep + review + missing`. Check for zero duplicate player UUIDs.
   The `needProof` count is players without a matching subject. Do not select
   replacement logins by username, timestamps, profile claims or Discord ID.
3. Apply V64 with the matching Treasury release. Confirm the unique player index
   and empty link-code and password-recovery tables. Start the matching plugin
   and Explorer together. Never run old writers against the new index. All
   existing Explorer sessions require one fresh login. Keycloak passwords,
   Minecraft balances, role grants and API keys are unchanged.
4. Verify a retained account with fresh logins in two browsers. Use a disposable
   account to confirm in-game linking, conflict rejection, password recovery,
   a new login and rejection of a consumed code. Check that an identity lookup
   outage reports temporary unavailability and cannot issue a link code.

## Player and staff actions

Players without an active link can sign in or register a web account and use
`/link` to generate their own five-minute code. Only the authenticated Minecraft
player should run `/treasuryapi ui link <code>` (a preview that links nothing)
and then `/treasuryapi ui link confirm <code>`. This restores access to their
UUID's finances. It cannot reset a different web account's password.

For held accounts, verify the Minecraft owner in game and verify control of
the intended web login separately. Record the decision in the private support
case. With linking paused, lock and inspect all review rows for that player.
Check the selected subject and UUID have no active links. Clear the reviewed
group in a transaction only once the conflict is resolved. Require fresh
in-game proof from the intended login, then verify both identifiers. Keep
unresolved groups on hold. Never request passwords or codes in a ticket.

## Abort or roll back

On a failed transaction verify the original rows remain intact. DDL can leave
empty backup and review tables. Verify both are empty and the live rows match
the snapshot before removing those empty tables for another attempt. If the
commit outcome is unknown, compare all three counts before taking any action.

After commit, keep writers stopped. Before V64, the original identity data can
be restored from the backup by copying all columns back into an empty active
table within one transaction. After V64, use the pre-window database snapshot
and matching binaries together, including Flyway history. Expire outstanding
codes and recovery requests before reopening. If other writes have resumed,
preserve them and reconcile the delta first. A blind snapshot restore would
lose subsequent transactions.
