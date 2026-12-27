-- ADT-296, ADT-307: registration only. While treasury.key_owner_relationship_check is off
-- the REST API does not consult the owner's relationship when it verifies a personal or
-- business key, so applying this migration changes no behaviour.
INSERT INTO feature_flags (name, description)
VALUES ('treasury.key_owner_relationship_check', 'Accept a personal or business API key only while its owner still holds the key''s account (personal) or is the active proprietor of the key''s firm (business)')
ON DUPLICATE KEY UPDATE name = VALUES(name);
