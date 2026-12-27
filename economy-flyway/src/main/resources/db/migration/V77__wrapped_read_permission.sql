-- PAR-654: permission for the explorer's staff page that reads every player's
-- stored Treasury Wrapped recap (/admin/wrapped, table treasury_wrapped, V68).
-- The key is defined in economy-explorer/lib/auth/policy.ts. The page is
-- read-only and changes nothing in the game.
--
-- A recap states one player's income, spending and trading partners for the
-- year, so wrapped.read is held by the admin role only. Other roles can be
-- given it in Admin -> Roles.
--
-- Roles are editable records (V31): an environment may have renamed away or
-- deleted the admin role, so seed it only where it still exists. INSERT IGNORE
-- keeps a second run harmless.
INSERT IGNORE INTO explorer_role_permission (role_key, permission)
SELECT d.role_key, 'wrapped.read'
  FROM explorer_role_definition d
 WHERE d.role_key = 'admin';
