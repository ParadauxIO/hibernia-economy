-- Read-only. Frozen expansion, shadow differences before edits, then current account projection.
SELECT firm_id, role_id, role_name, subject_type,
       bin_to_uuid(subject_uuid_bin) AS player_uuid, before_grants, after_grants
FROM firm_access_migration
ORDER BY firm_id, role_id, subject_type, subject_uuid_bin;

SELECT firm_id, role_id, account_id, bin_to_uuid(subject_uuid_bin) AS player_uuid,
       legacy_value, candidate_value
FROM firm_permission_drift
ORDER BY firm_id, role_id, account_id, subject_uuid_bin;

SELECT fa.firm_id, ea.account_id, bin_to_uuid(ea.subject_uuid_bin) AS player_uuid,
       aa.level AS stored_tier, ea.level AS enforced_tier
FROM effective_account_access ea
JOIN firm_accounts fa ON fa.account_id=ea.account_id AND fa.removed_at IS NULL
LEFT JOIN account_access aa ON aa.account_id=ea.account_id AND aa.subject_uuid_bin=ea.subject_uuid_bin
 AND aa.removed_at IS NULL
WHERE (aa.level IS NULL AND ea.level<>'VIEWER') OR (aa.level IS NOT NULL AND aa.level<>ea.level)
UNION ALL
SELECT fa.firm_id, aa.account_id, bin_to_uuid(aa.subject_uuid_bin), aa.level, NULL
FROM account_access aa JOIN firm_accounts fa ON fa.account_id=aa.account_id AND fa.removed_at IS NULL
LEFT JOIN effective_account_access ea ON ea.account_id=aa.account_id AND ea.subject_uuid_bin=aa.subject_uuid_bin
WHERE aa.removed_at IS NULL AND ea.account_id IS NULL;
