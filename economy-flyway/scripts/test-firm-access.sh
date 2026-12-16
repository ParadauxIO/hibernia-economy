#!/usr/bin/env bash
# Run against an empty disposable V60 database. Accepts ordinary MariaDB client options.
set -euo pipefail
cd "$(dirname "$0")/../.."
db() { mariadb --batch --skip-column-names "${connection[@]}" "$@"; }
connection=("$@")
[[ $(db -e 'SELECT DATABASE()') == *test* ]] || { echo "Use a test database" >&2; exit 1; }
[[ $(db -e 'SELECT COUNT(*) FROM firm') == 0 ]]
[[ $(db -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='firm_action'") == 0 ]]
db <<'SQL'
INSERT INTO firm(firm_id,display_name,proprietor_uuid_bin) VALUES(1001,'Acme',UNHEX(LPAD('1',32,'0')));
INSERT INTO firm_role(role_id,firm_id,name,rank_order) VALUES(1001,1001,'Owner',1),(1002,1001,'Director',2),(1003,1001,'Cashier',3),(1004,1001,'Stock',4),(1005,1001,'Staff',5);
INSERT INTO firm_role_permission(role_id,permission) VALUES(1002,'ADMIN'),(1003,'FINANCIAL'),(1003,'CHESTSHOP'),(1004,'CHESTSHOP'),(1005,'DEFAULT');
INSERT INTO firm_employee(firm_id,player_uuid_bin,role_id) SELECT firm_id,UNHEX(LPAD(role_id-1000,32,'0')),role_id FROM firm_role WHERE firm_id=1001 AND role_id>1001;
INSERT INTO accounts(account_id,account_type,owner_uuid_bin,display_name) VALUES(1001,'BUSINESS',UNHEX(LPAD('1',32,'0')),'Acme');
INSERT INTO firm_accounts(firm_id,account_id) VALUES(1001,1001);
INSERT INTO firm_role_permission VALUES(1005,'ADMIN',CURRENT_TIMESTAMP);
INSERT INTO account_access(account_id,subject_uuid_bin,level,added_by_uuid_bin)
VALUES(1001,UNHEX(LPAD('2',32,'0')),'AUTHORIZER',UNHEX(LPAD('1',32,'0'))),
      (1001,UNHEX(LPAD('5',32,'0')),'VIEWER',UNHEX(LPAD('1',32,'0'))),
      (1001,UNHEX(LPAD('6',32,'0')),'MEMBER',UNHEX(LPAD('1',32,'0')));
INSERT INTO firm_employee(firm_id,player_uuid_bin,role_id,joined_at,left_at,removed_by_uuid_bin)
VALUES(1001,UNHEX(LPAD('6',32,'0')),1002,CURRENT_TIMESTAMP - INTERVAL 1 DAY,CURRENT_TIMESTAMP,UNHEX(LPAD('1',32,'0')));
SQL
migrations=economy-flyway/src/main/resources/db/migration
db < "$migrations"/V61__firm_actions.sql
db < "$migrations"/V62__firm_access_editor.sql
db < "$migrations"/V63__firm_shadow_comparison.sql
expect() {
  local actual
  actual=$(db -e "$2")
  [[ "$actual" == "$1" ]] || { echo "Expected $1, got $actual for $2" >&2; exit 1; }
}
expect 10 "SELECT COUNT(*) FROM firm_access_migration"
expect 0 "SELECT COUNT(*) FROM firm_role_grants WHERE role_id=1005"
expect VIEWER "SELECT level FROM effective_account_access WHERE subject_uuid_bin=UNHEX(LPAD('5',32,'0'))"
expect 1 "SELECT COUNT(*) FROM effective_account_access WHERE subject_uuid_bin=UNHEX(LPAD('6',32,'0'))"
expect 0 "SELECT COUNT(*) FROM firm_employee_actions WHERE subject_uuid_bin=UNHEX(LPAD('6',32,'0'))"
expect 'chestshop.create,chestshop.destroy,chestshop.stock' "SELECT GROUP_CONCAT(permission ORDER BY permission) FROM firm_role_grants WHERE role_id=1004"
expect 'chestshop.create,chestshop.destroy,chestshop.stock,finance.read,money.spend,sales.export,sales.read,sales.summary,webhook.manage' "SELECT after_grants FROM firm_access_migration WHERE role_id=1003 AND subject_type='EMPLOYEE'"
expect 1 "SELECT COUNT(*) FROM firm_role_grants WHERE role_id=1002 AND permission='roles.manage'"
expect 0 "SELECT COUNT(*) FROM firm_role_grants WHERE role_id=1002 AND permission='chestshop.stock'"
director="UNHEX(LPAD('2',32,'0'))"
owner="UNHEX(LPAD('1',32,'0'))"
reject() {
  local error
  if error=$(db -e "START TRANSACTION; CALL change_firm_role(1001,$2); COMMIT" 2>&1); then
    echo "Unexpected success for $2" >&2; exit 1
  fi
  [[ "$error" == *"($1)"* ]] || { echo "$error" >&2; exit 1; }
}
expect 0 "SELECT active FROM firm_permission_mode"
expect 1 "SELECT COUNT(*) FROM firm_role_permission WHERE role_id=1002 AND permission='ADMIN' AND deleted_at IS NULL"
db -e "UPDATE feature_flags SET enabled=1 WHERE name='business.permissions.shadow'"
expect 3 "SELECT COUNT(*) FROM firm_permission_drift"
# Ignore both directions of archived drift. A removed link on a live account
# still changes effective access, so its stale stored memberships must surface.
db -e "UPDATE accounts SET is_archived=1 WHERE account_id=1001"
expect 0 "SELECT COUNT(*) FROM firm_permission_drift"
db -e "UPDATE firm_accounts SET removed_at=NOW() WHERE account_id=1001"
expect 0 "SELECT COUNT(*) FROM firm_permission_drift"
db -e "UPDATE accounts SET is_archived=0 WHERE account_id=1001"
expect 2 "SELECT COUNT(*) FROM firm_permission_drift WHERE account_id=1001 AND candidate_value IS NULL"
db -e "UPDATE firm_accounts SET removed_at=NULL WHERE account_id=1001"
# Overlapping sources must produce one difference per effective action.
db -e "INSERT INTO firm_role_permission(role_id,permission) VALUES(1002,'FINANCIAL');
 DELETE FROM firm_node_grant WHERE role_id=1002 AND source='ADMIN' AND permission='money.spend'"
expect 0 "SELECT COUNT(*) FROM firm_permission_drift WHERE role_id=1002"
db -e "DELETE FROM firm_node_grant WHERE role_id=1002 AND permission='money.spend';
 INSERT INTO firm_node_grant VALUES(1002,'ADMIN','chestshop.stock'),(1002,'FINANCIAL','chestshop.stock')"
expect 1 "SELECT COUNT(*) FROM firm_permission_drift WHERE role_id=1002 AND legacy_value='money.spend'"
expect 1 "SELECT COUNT(*) FROM firm_permission_drift WHERE role_id=1002 AND candidate_value='chestshop.stock'"
db -e "DELETE FROM firm_role_permission WHERE role_id=1002 AND permission='FINANCIAL';
 UPDATE firm_role_permission SET deleted_at=NULL WHERE role_id=1002 AND permission='ADMIN'"
expect 3 "SELECT COUNT(*) FROM firm_permission_drift"
# Existing commands must continue working and mirror overlapping grants.
db -e "START TRANSACTION; CALL change_firm_role(1001,$owner,'ADD','Stock',NULL,NULL,'finance.read,money.spend,sales.export,sales.read,sales.summary,webhook.manage',NULL); COMMIT"
expect 1 "SELECT COUNT(*) FROM firm_role_grants WHERE role_id=1004 AND permission='money.spend'"
db -e "UPDATE firm_role_permission SET deleted_at=NOW() WHERE role_id=1004 AND permission='FINANCIAL'"
expect 0 "SELECT COUNT(*) FROM firm_role_grants WHERE role_id=1004 AND permission='money.spend'"
expect 0 "SELECT COUNT(*) FROM firm_permission_drift WHERE role_id IS NOT NULL"
db -e "UPDATE feature_flags SET enabled=1 WHERE name='business.permissions.enabled'"
expect 0 "SELECT COUNT(*) FROM effective_account_access WHERE subject_uuid_bin=UNHEX(LPAD('6',32,'0'))"
db -e "UPDATE feature_flags SET enabled=0 WHERE name='business.permissions.enabled'"
expect 1 "SELECT COUNT(*) FROM effective_account_access WHERE subject_uuid_bin=UNHEX(LPAD('6',32,'0'))"
reject 45005 "$owner,'DELETE','Director',NULL,NULL,'',0"
db -e "UPDATE feature_flags SET enabled=1 WHERE name='business.permissions.enabled'"
reject 45005 "$owner,'DELETE','Director',NULL,NULL,'',0"
db -e "UPDATE feature_flags SET enabled=1 WHERE name='business.role_edits'"
reject 45002 "$owner,'DELETE','Director',NULL,NULL,'',0"
reject 45001 "UNHEX(LPAD('4',32,'0')),'ADD','Stock',NULL,NULL,'money.spend',0"
db -e "START TRANSACTION; CALL change_firm_role(1001,$director,'SAVE','Director','Books',2,'finance.read',1); COMMIT"
reject 45002 "$owner,'SAVE','Books','Books',2,'money.spend',0"
reject 45001 "$director,'ADD','Books',NULL,NULL,'money.spend',1"
db < "$migrations"/V61__firm_actions.sql
db < "$migrations"/V63__firm_shadow_comparison.sql
expect 10 "SELECT COUNT(*) FROM firm_access_migration"
expect 2 "SELECT COUNT(*) FROM firm_access_history"
if db -e "UPDATE feature_flags SET enabled=0 WHERE name='business.permissions.enabled'" 2>/dev/null; then
  echo 'Unsafe rollback accepted' >&2; exit 1
fi
db -e "UPDATE feature_flags SET enabled=0 WHERE name='business.role_edits'"
reject 45005 "$owner,'ADD','Books',NULL,NULL,'money.spend',NULL"
expect VIEWER "SELECT level FROM effective_account_access WHERE subject_uuid_bin=$director"
expect 0 "SELECT COUNT(*) FROM account_read_access_api WHERE subject_uuid_bin=$director"
expect 1 "SELECT COUNT(*) FROM account_read_access_web WHERE subject_uuid_bin=$director"
db < ops/firm-access-report.sql
echo 'Firm migration, retry, stale edits and revocation passed.'
