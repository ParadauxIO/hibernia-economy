-- ADT-269: registration only. While treasury.government_key_access_check is off the
-- REST API does not consult account access when it verifies a government key, so
-- applying this migration changes no behaviour. Operators enable the flag once the
-- LuckPerms group sync (explorer_lp_group_member) is running on the server.
INSERT INTO feature_flags (name, description)
VALUES ('treasury.government_key_access_check', 'Accept a government API key only while its owner can spend from the key''s account (ownership, a direct member or authorizer row, or a synced group)')
ON DUPLICATE KEY UPDATE name = VALUES(name);
