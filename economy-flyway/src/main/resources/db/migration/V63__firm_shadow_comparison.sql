-- Only the diagnostic view changes. Probe indexed grants before DISTINCT
-- so overlapping bundles collapse only after finding a missing/extra action.
-- Grant source is irrelevant to the effective permission.
CREATE OR REPLACE VIEW firm_permission_drift AS
SELECT DISTINCT r.firm_id,p.role_id,NULL AS account_id,NULL AS subject_uuid_bin,
       b.permission AS legacy_value,NULL AS candidate_value
FROM firm_role_permission p
JOIN firm_role r ON r.role_id=p.role_id AND r.deleted_at IS NULL
JOIN firm_bundle_nodes b ON b.bundle=p.permission
LEFT JOIN firm_node_grant g ON g.role_id=p.role_id AND g.permission=b.permission
WHERE p.deleted_at IS NULL AND g.role_id IS NULL
UNION ALL
SELECT DISTINCT r.firm_id,g.role_id,NULL,NULL,NULL,g.permission
FROM firm_node_grant g
JOIN firm_role r ON r.role_id=g.role_id AND r.deleted_at IS NULL
LEFT JOIN (firm_role_permission p JOIN firm_bundle_nodes b ON b.bundle=p.permission)
  ON p.role_id=g.role_id AND p.deleted_at IS NULL AND b.permission=g.permission
WHERE p.role_id IS NULL
UNION ALL
-- Archived accounts retain historical access rows. Keep removed links on
-- live accounts in this direction to detect stale spending authority.
SELECT f.firm_id,NULL,f.account_id,a.subject_uuid_bin,a.level,t.level
FROM firm_accounts f
JOIN accounts c ON c.account_id=f.account_id AND c.is_archived=0
JOIN account_access a ON a.account_id=f.account_id AND a.removed_at IS NULL
LEFT JOIN firm_treasury_access t ON t.firm_id=f.firm_id AND t.subject_uuid_bin=a.subject_uuid_bin AND f.removed_at IS NULL
WHERE a.level<>'VIEWER' AND (t.level IS NULL OR a.level<>t.level)
UNION ALL
SELECT f.firm_id,NULL,f.account_id,t.subject_uuid_bin,NULL,t.level
FROM firm_accounts f
JOIN accounts c ON c.account_id=f.account_id AND c.is_archived=0
JOIN firm_treasury_access t ON t.firm_id=f.firm_id
LEFT JOIN account_access a ON a.account_id=f.account_id AND a.subject_uuid_bin=t.subject_uuid_bin AND a.removed_at IS NULL
WHERE f.removed_at IS NULL AND t.level<>'VIEWER' AND (a.level IS NULL OR a.level='VIEWER');
