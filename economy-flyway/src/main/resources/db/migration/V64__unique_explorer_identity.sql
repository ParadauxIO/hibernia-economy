-- Existing sites must run the identity reconciliation before this migration.
-- Fail rather than pick one of several claimants by timestamp or username.
CREATE TABLE IF NOT EXISTS explorer_identity_review LIKE explorer_identity;
ALTER TABLE explorer_identity ADD UNIQUE KEY uq_identity_player (player_uuid_bin);
-- Pending codes may still refer to local Auth.js subjects.
DELETE FROM explorer_link_code;
DELETE FROM explorer_password_recovery;
