# Withdrawn namespace migration fixtures

These exact historical scripts are used only by tests. They are outside Flyway
resource locations and must not be deployed.

- The migration guard's tests use them to reconstruct their bases.
- `upgrade-test.sh` replays V40 as the next migration over the
  [dirty-data seed](../dirty-data/seed.sql) and requires its preflight to refuse
  it. V40 passed the upgrade test while that test migrated an empty database.

V40/V41 ran only on disposable staging, which requires a pre-V40 backup restore.
Their version numbers are retired; V42 remains unchanged.
