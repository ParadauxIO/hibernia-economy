-- A dedicated Explorer permission for editing a firm's roles on the web
-- (/firms/<name>/access). Until now that action was gated on firm.read, so an
-- administrator could not take role editing away from a player without also
-- taking away their firm roster reads. Keys are defined in
-- economy-explorer/lib/auth/policy.ts.
--
-- Every role that holds firm.read gets firm.roles.manage, so nobody's
-- effective access changes when this applies. Roles are editable records (V31),
-- including renamed and custom ones, so the grant follows firm.read rather than
-- naming roles. Whether a person may still edit a given firm's roles is decided
-- by the firm's own permissions as before; this only adds the platform gate.
INSERT IGNORE INTO explorer_role_permission (role_key, permission)
SELECT role_key, 'firm.roles.manage'
  FROM explorer_role_permission
 WHERE permission = 'firm.read';
