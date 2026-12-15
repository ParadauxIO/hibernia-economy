-- Additive rollout. Leave the legacy enum and all existing grants intact.
INSERT IGNORE INTO feature_flags(name,description,enabled) VALUES
 ('business.permissions.shadow','Compare legacy grants and account tiers with the new policy every minute.',0),
 ('business.permissions.enabled','Use granular firm permissions. Upgrade all readers and review shadow results first.',0);

CREATE OR REPLACE VIEW firm_permission_mode AS
SELECT EXISTS(SELECT 1 FROM feature_flags WHERE name='business.permissions.enabled' AND enabled=1) AS active;

CREATE TABLE IF NOT EXISTS firm_action (
    permission VARCHAR(48) PRIMARY KEY,
    area VARCHAR(32) NOT NULL,
    description VARCHAR(255) NOT NULL,
    legacy_admin BOOLEAN NOT NULL DEFAULT FALSE,
    legacy_financial BOOLEAN NOT NULL DEFAULT FALSE,
    legacy_shop BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO firm_action VALUES
 ('staff.invite','Staff','Invite employees',1,0,0),
 ('staff.rescind','Staff','Withdraw pending offers',1,0,0),
 ('staff.remove','Staff','Dismiss employees',1,0,0),
 ('staff.assign','Staff','Assign any non-owner role, including roles with full control',1,0,0),
 ('staff.promote','Staff','Promote another employee one rank',1,0,0),
 ('staff.demote','Staff','Move an employee down one rank',1,0,0),
 ('roles.manage','Roles','Edit all roles and permissions, including your own',1,0,0),
 ('profile.hq','Profile','Change headquarters',1,0,0),
 ('profile.discord','Profile','Change the Discord invite',1,0,0),
 ('finance.balance','Finance','Check individual account balances in game',0,0,0),
 ('finance.history','Finance','Read firm and account transaction history in game',0,0,0),
 ('finance.read','Finance','Read all finances, including Explorer statements and exports',1,1,0),
 ('money.spend','Money','Spend funds and manage recurring payments',1,1,0),
 ('money.authorize','Money','Authorize Treasury operations and spend funds',1,0,0),
 ('account.create','Accounts','Open new firm accounts',0,0,0),
 ('account.alias','Accounts','Set or clear shop aliases',0,0,0),
 ('account.default','Accounts','Change the default firm account',0,0,0),
 ('account.archive','Accounts','Archive accounts and sweep their balance',0,0,0),
 ('chestshop.create','ChestShop','Create shop signs for the firm',0,0,1),
 ('chestshop.destroy','ChestShop','Remove shop signs and break protected shops',0,0,1),
 ('chestshop.stock','ChestShop','Open and restock shop containers',0,0,1),
 ('sales.read','Sales','Inspect sales and customer details in game',1,1,0),
 ('sales.summary','Sales','Read summary reports in game',1,1,0),
 ('sales.export','Sales','Open the detailed Explorer sales report and get its link in game',1,1,0),
 ('sales.configure','Sales','Configure sales notifications',1,0,0),
 ('webhook.manage','Integrations','Subscribe to firm notifications',1,1,0);

-- Keep a frozen report. Empty roles, former grants and proprietor exceptions
-- must be visible even when there is no active permission row.
CREATE TABLE IF NOT EXISTS firm_access_migration (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    firm_id INT NOT NULL,
    role_id INT NULL,
    role_name VARCHAR(64),
    subject_uuid_bin BINARY(16),
    subject_type VARCHAR(16) NOT NULL,
    before_grants TEXT NOT NULL,
    after_grants TEXT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS firm_access_cutover (
    version INT PRIMARY KEY, completed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB;

CREATE OR REPLACE VIEW firm_legacy_expansion AS
SELECT DISTINCT p.role_id, a.permission FROM firm_role_permission p
JOIN firm_role r ON r.role_id=p.role_id AND r.deleted_at IS NULL
JOIN firm_action a ON (p.permission='ADMIN' AND a.legacy_admin)
 OR (p.permission='FINANCIAL' AND a.legacy_financial)
 OR (p.permission='CHESTSHOP' AND a.legacy_shop)
WHERE p.deleted_at IS NULL;

-- Keep the source of each grant so revoking one overlapping bundle cannot
-- remove another one. Legacy clients write only the original enum table.
CREATE TABLE IF NOT EXISTS firm_node_grant (
 role_id INT NOT NULL,
 source VARCHAR(16) NOT NULL,
 permission VARCHAR(48) NOT NULL,
 PRIMARY KEY(role_id,source,permission),
 FOREIGN KEY(role_id) REFERENCES firm_role(role_id) ON DELETE CASCADE,
 FOREIGN KEY(permission) REFERENCES firm_action(permission)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE OR REPLACE VIEW firm_bundle_nodes AS
SELECT _utf8mb4'ADMIN' COLLATE utf8mb4_unicode_ci AS bundle,permission FROM firm_action WHERE legacy_admin
UNION ALL SELECT _utf8mb4'FINANCIAL' COLLATE utf8mb4_unicode_ci,permission FROM firm_action WHERE legacy_financial
UNION ALL SELECT _utf8mb4'CHESTSHOP' COLLATE utf8mb4_unicode_ci,permission FROM firm_action WHERE legacy_shop;

DELIMITER $$
CREATE OR REPLACE TRIGGER firm_grants_insert AFTER INSERT ON firm_role_permission FOR EACH ROW
BEGIN
 INSERT IGNORE INTO firm_node_grant(role_id,source,permission)
 SELECT NEW.role_id,bundle,permission FROM firm_bundle_nodes
 WHERE bundle=NEW.permission AND NEW.deleted_at IS NULL;
END$$
CREATE OR REPLACE TRIGGER firm_grants_update AFTER UPDATE ON firm_role_permission FOR EACH ROW
BEGIN
 DELETE FROM firm_node_grant WHERE role_id=OLD.role_id AND source=OLD.permission;
 INSERT IGNORE INTO firm_node_grant(role_id,source,permission)
 SELECT NEW.role_id,bundle,permission FROM firm_bundle_nodes
 WHERE bundle=NEW.permission AND NEW.deleted_at IS NULL;
END$$
CREATE OR REPLACE TRIGGER firm_grants_delete AFTER DELETE ON firm_role_permission FOR EACH ROW
BEGIN
 DELETE FROM firm_node_grant WHERE role_id=OLD.role_id AND source=OLD.permission;
END$$
DELIMITER ;

START TRANSACTION;
-- A locking read serializes the initial copy with writes from old servers.
INSERT IGNORE INTO firm_node_grant(role_id,source,permission)
SELECT rp.role_id,b.bundle,b.permission FROM firm_role_permission rp
JOIN firm_bundle_nodes b ON b.bundle=rp.permission
WHERE rp.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM firm_access_cutover WHERE version=1)
LOCK IN SHARE MODE;


INSERT INTO firm_access_migration(firm_id,role_id,role_name,subject_type,before_grants,after_grants)
SELECT r.firm_id,r.role_id,r.name,IF(r.deleted_at IS NULL,'ROLE','DELETED'),
 COALESCE((SELECT GROUP_CONCAT(permission ORDER BY permission) FROM firm_role_permission p
 WHERE p.role_id=r.role_id AND p.deleted_at IS NULL),''),
 COALESCE((SELECT GROUP_CONCAT(permission ORDER BY permission) FROM (SELECT DISTINCT role_id,permission FROM firm_node_grant) e WHERE e.role_id=r.role_id),'')
FROM firm_role r WHERE NOT EXISTS (SELECT 1 FROM firm_access_cutover WHERE version=1);

INSERT INTO firm_access_migration(firm_id,role_id,role_name,subject_uuid_bin,subject_type,before_grants,after_grants)
SELECT m.firm_id,m.role_id,m.role_name,e.player_uuid_bin,'EMPLOYEE',m.before_grants,m.after_grants
FROM firm_access_migration m JOIN firm_employee e ON m.firm_id=e.firm_id AND m.role_id=e.role_id
JOIN firm f ON f.firm_id=m.firm_id
WHERE e.left_at IS NULL AND e.player_uuid_bin<>f.proprietor_uuid_bin
 AND NOT EXISTS (SELECT 1 FROM firm_access_cutover WHERE version=1);

INSERT INTO firm_access_migration(firm_id,subject_uuid_bin,subject_type,before_grants,after_grants)
SELECT firm_id,proprietor_uuid_bin,'OWNER','OWNERSHIP','OWNERSHIP' FROM firm
WHERE NOT EXISTS (SELECT 1 FROM firm_access_cutover WHERE version=1);

INSERT IGNORE INTO firm_access_cutover(version) VALUES (1);
COMMIT;

CREATE OR REPLACE VIEW firm_role_grants AS
SELECT DISTINCT g.role_id,g.permission FROM firm_node_grant g
JOIN firm_role r ON r.role_id=g.role_id WHERE r.deleted_at IS NULL;

CREATE OR REPLACE VIEW firm_active_permission AS
SELECT p.role_id,CAST(p.permission AS CHAR(48) CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci AS permission
FROM firm_role_permission p WHERE p.deleted_at IS NULL AND (SELECT active FROM firm_permission_mode)=0
UNION ALL
SELECT role_id,permission FROM firm_role_grants WHERE (SELECT active FROM firm_permission_mode)=1;

CREATE OR REPLACE VIEW firm_employee_actions AS
SELECT e.firm_id,e.player_uuid_bin AS subject_uuid_bin,g.permission
FROM firm_employee e JOIN firm_role r ON r.role_id=e.role_id AND r.firm_id=e.firm_id
JOIN firm_role_grants g ON g.role_id=r.role_id
WHERE e.left_at IS NULL AND r.deleted_at IS NULL;

CREATE OR REPLACE VIEW firm_treasury_access AS
SELECT firm_id,subject_uuid_bin,
 CAST(CASE MAX(tier) WHEN 3 THEN 'AUTHORIZER' WHEN 2 THEN 'MEMBER' ELSE 'VIEWER' END AS CHAR(10) CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci AS level
FROM (
 SELECT firm_id,proprietor_uuid_bin AS subject_uuid_bin,3 AS tier FROM firm
 UNION ALL
 SELECT firm_id,subject_uuid_bin,CASE permission WHEN 'money.authorize' THEN 3 WHEN 'money.spend' THEN 2 ELSE 1 END
 FROM firm_employee_actions WHERE permission IN ('money.authorize','money.spend','finance.read')
) tiers GROUP BY firm_id,subject_uuid_bin;

CREATE OR REPLACE VIEW firm_financial_access_web AS
SELECT firm_id,subject_uuid_bin FROM firm_treasury_access WHERE (SELECT active FROM firm_permission_mode)=1
UNION SELECT firm_id,proprietor_uuid_bin FROM firm
UNION SELECT e.firm_id,e.player_uuid_bin FROM firm_employee e
JOIN firm_role r ON r.role_id=e.role_id AND r.firm_id=e.firm_id AND r.deleted_at IS NULL
JOIN firm_role_permission p ON p.role_id=r.role_id AND p.deleted_at IS NULL
WHERE e.left_at IS NULL AND p.permission IN ('FINANCIAL','ADMIN') AND (SELECT active FROM firm_permission_mode)=0;

-- Compare actual projected account access and the candidate policy, in both
-- directions. Only the aggregate goes to logs. Details stay in the database.
CREATE OR REPLACE VIEW firm_permission_drift AS
SELECT r.firm_id,x.role_id,NULL AS account_id,NULL AS subject_uuid_bin,x.permission AS legacy_value,
       NULL AS candidate_value
FROM firm_legacy_expansion x JOIN firm_role r USING(role_id)
LEFT JOIN firm_role_grants g ON g.role_id=x.role_id AND g.permission=x.permission
WHERE g.role_id IS NULL
UNION ALL
SELECT r.firm_id,g.role_id,NULL,NULL,NULL,g.permission
FROM firm_role_grants g JOIN firm_role r USING(role_id)
LEFT JOIN firm_legacy_expansion x ON x.role_id=g.role_id AND x.permission=g.permission
WHERE x.role_id IS NULL
UNION ALL
SELECT f.firm_id,NULL,f.account_id,a.subject_uuid_bin,a.level,t.level
FROM firm_accounts f JOIN account_access a ON a.account_id=f.account_id AND a.removed_at IS NULL
LEFT JOIN firm_treasury_access t ON t.firm_id=f.firm_id AND t.subject_uuid_bin=a.subject_uuid_bin AND f.removed_at IS NULL
WHERE a.level<>'VIEWER' AND (t.level IS NULL OR a.level<>t.level)
UNION ALL
SELECT f.firm_id,NULL,f.account_id,t.subject_uuid_bin,NULL,t.level
FROM firm_accounts f JOIN firm_treasury_access t ON t.firm_id=f.firm_id
LEFT JOIN account_access a ON a.account_id=f.account_id AND a.subject_uuid_bin=t.subject_uuid_bin AND a.removed_at IS NULL
WHERE f.removed_at IS NULL AND t.level<>'VIEWER' AND (a.level IS NULL OR a.level='VIEWER');

-- Live authority wins over stale materialized memberships in either direction.
CREATE OR REPLACE VIEW effective_account_access AS
SELECT a.account_id,a.subject_uuid_bin,a.level FROM account_access a
WHERE a.removed_at IS NULL AND ((SELECT active FROM firm_permission_mode)=0 OR a.level='VIEWER'
 OR NOT EXISTS (SELECT 1 FROM firm_accounts f WHERE f.account_id=a.account_id))
UNION
SELECT f.account_id,t.subject_uuid_bin,t.level FROM firm_accounts f
JOIN firm_treasury_access t ON t.firm_id=f.firm_id WHERE f.removed_at IS NULL AND (SELECT active FROM firm_permission_mode)=1;

CREATE OR REPLACE VIEW account_read_access_api AS
SELECT account_id,subject_uuid_bin FROM effective_account_access WHERE level IN ('MEMBER','AUTHORIZER');
CREATE OR REPLACE VIEW account_read_access_web AS
SELECT account_id,subject_uuid_bin FROM effective_account_access
UNION
SELECT aga.account_id,gm.player_uuid_bin FROM account_group_access aga
JOIN explorer_lp_group_member gm ON gm.lp_group=aga.lp_group
WHERE aga.removed_at IS NULL AND gm.synced_at>CURRENT_TIMESTAMP-INTERVAL 1 HOUR
UNION
SELECT fa.account_id,ff.subject_uuid_bin FROM firm_accounts fa
JOIN firm_financial_access_web ff ON ff.firm_id=fa.firm_id WHERE fa.removed_at IS NULL;

CREATE TABLE IF NOT EXISTS firm_access_history (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 firm_id INT NOT NULL, actor BINARY(16) NOT NULL, changed_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
 operation VARCHAR(32) NOT NULL, details TEXT NOT NULL, KEY by_firm(firm_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Recheck entitlement at dispatch time, including deliveries queued before a revoke.
CREATE OR REPLACE VIEW authorized_webhook AS
SELECT s.* FROM webhook_subscription s
WHERE (s.api_key_id IS NULL OR EXISTS (SELECT 1 FROM api_keys k WHERE k.key_id=s.api_key_id
 AND k.revoked=0 AND (k.expires_at IS NULL OR k.expires_at>CURRENT_TIMESTAMP) AND k.owner_uuid_bin=s.owner_uuid_bin))
AND (s.firm_id IS NULL OR EXISTS (SELECT 1 FROM firm f WHERE f.firm_id=s.firm_id AND f.is_archived=0
 AND (f.proprietor_uuid_bin=s.owner_uuid_bin OR (s.api_key_id IS NULL AND EXISTS
 (SELECT 1 FROM firm_employee_actions e WHERE e.firm_id=s.firm_id AND e.subject_uuid_bin=s.owner_uuid_bin AND e.permission='webhook.manage')))));
