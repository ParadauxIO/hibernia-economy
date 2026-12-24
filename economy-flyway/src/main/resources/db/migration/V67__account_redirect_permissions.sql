-- Permissions for the explorer's account redirect tool (/admin/account-redirects),
-- which lists account_redirects (V2) and asks treasury-rest-api to change it.
-- Keys are defined in economy-explorer/lib/auth/policy.ts.
--
-- account_redirects.manage lets its holder point a Minecraft account's Vault
-- payments at a government account, which lets that Minecraft account spend the
-- government account's money in game. Only the admin role gets it here.
--
-- Roles are editable records (V31): an environment may have renamed away or
-- deleted the admin role, so seed it only where it still exists.
INSERT IGNORE INTO explorer_role_permission (role_key, permission)
SELECT d.role_key, p.permission
  FROM explorer_role_definition d
  JOIN (SELECT 'admin' AS role_key, 'account_redirects.read' AS permission
        UNION ALL SELECT 'admin', 'account_redirects.manage') p ON p.role_key = d.role_key;
