-- =============================================================================
-- Dirty-data seed for economy-flyway/scripts/upgrade-test.sh.
--
-- Rows that today's schema accepts and that a migration is tempted to assume do
-- not exist: names shared across players, firms, government accounts, plugin
-- wallets and shop aliases; blank and space-padded names; names that differ only
-- by case or accent; placeholder players; and money already in the ledger.
-- Production held every one of these shapes on 2026-12-24 except the blank and
-- padded names, which the applications prevent but no constraint does.
--
-- The upgrade test loads the BASE ref's copy of this file after migrating with
-- the base's migrations, then applies this checkout's migrations on top. A
-- migration that only installs on clean data fails there, before it can stop a
-- production server at startup.
--
-- Rules for editing:
--   * Every statement must load on the schema of the commit it is committed in
--     (the upgrade test loads this checkout's copy after a full migration).
--   * Plain INSERTs with explicit column lists and ids from 900001 up. No
--     DELIMITER blocks, no INSERT IGNORE: a row that stops loading is a failure.
--   * Postings must sum to zero per transaction; ops/money-invariants.sql runs
--     on the result.
--   * Add a row when production turns out to hold a shape this file lacks. Do
--     not remove a clash to make a migration pass: the withdrawn V40 is replayed
--     against this file and must keep being refused.
-- =============================================================================
SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- Players
-- ---------------------------------------------------------------------------
INSERT INTO economy_players (player_uuid_bin, current_name) VALUES
  (UNHEX('d1a7da7a000040008000000000000001'), 'Clash'),        -- also the name of their own firm
  (UNHEX('d1a7da7a000040008000000000000002'), 'Rival'),        -- also the name of somebody else's firm
  (UNHEX('d1a7da7a000040008000000000000003'), 'OldShop'),      -- also the name of a disbanded firm
  (UNHEX('d1a7da7a000040008000000000000004'), 'GovLinked'),    -- pre-Treasury government identity, redirected
  (UNHEX('d1a7da7a000040008000000000000005'), 'GovUnlinked'),  -- pre-Treasury government identity, not redirected
  (UNHEX('d1a7da7a000040008000000000000006'), 'D1A7DA7A000040008000000000000006'), -- placeholder: name = HEX(uuid)
  (UNHEX('d1a7da7a000040008000000000000007'), 'Trail'),        -- a firm is called 'Trail ' (trailing space)
  (UNHEX('d1a7da7a000040008000000000000008'), ' Lead'),        -- leading space
  (UNHEX('d1a7da7a000040008000000000000009'), ''),             -- blank
  (UNHEX('d1a7da7a00004000800000000000000a'), 'Zoe'),          -- a firm is called 'Zoë', equal under utf8mb4_unicode_ci
  (UNHEX('d1a7da7a00004000800000000000000b'), 'mixedcase'),    -- a firm is called 'MixedCase'
  (UNHEX('d1a7da7a00004000800000000000000c'), 'Ghost'),        -- a plugin wallet and a shop alias use this name
  (UNHEX('d1a7da7a00004000800000000000000d'), 'MegaCorp');     -- a government account and an active firm use it too

-- ---------------------------------------------------------------------------
-- Accounts
-- ---------------------------------------------------------------------------
INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name, is_archived, allow_overdraft, credit_limit, system_plugin_key) VALUES
  -- Personal wallets: the label repeats the owner's name, is NULL, or is blank.
  (900001, 'PERSONAL',   UNHEX('d1a7da7a000040008000000000000001'), 'Clash',       0, 0, 0.00, NULL),
  (900002, 'PERSONAL',   UNHEX('d1a7da7a000040008000000000000002'), NULL,          0, 0, 0.00, NULL),
  (900003, 'PERSONAL',   UNHEX('d1a7da7a000040008000000000000003'), '',            0, 0, 0.00, NULL),
  (900004, 'PERSONAL',   UNHEX('d1a7da7a000040008000000000000004'), 'GovLinked',   0, 0, 0.00, NULL),
  (900005, 'PERSONAL',   UNHEX('d1a7da7a000040008000000000000005'), 'GovUnlinked', 0, 0, 0.00, NULL),
  (900006, 'PERSONAL',   UNHEX('d1a7da7a000040008000000000000007'), 'Trail',       1, 0, 0.00, NULL),  -- archived
  (900007, 'PERSONAL',   UNHEX('d1a7da7a00004000800000000000000e'), 'NoDirectory', 0, 0, 0.00, NULL),  -- owner has no economy_players row
  -- Government accounts.
  (900010, 'GOVERNMENT', UNHEX('d1a7da7a0000400080000000000000f0'), 'SeedMint',    0, 1, -1.00, NULL), -- faucet, goes negative
  (900011, 'GOVERNMENT', UNHEX('d1a7da7a000040008000000000000004'), 'GovLinked',   0, 0, 0.00, NULL),  -- owned by the same-named player UUID
  (900012, 'GOVERNMENT', UNHEX('d1a7da7a000040008000000000000005'), 'GovUnlinked', 0, 0, 0.00, NULL),
  (900013, 'GOVERNMENT', UNHEX('d1a7da7a0000400080000000000000f0'), 'MegaCorp',    0, 0, 0.00, NULL),  -- active firm and player of this name
  (900014, 'GOVERNMENT', UNHEX('d1a7da7a0000400080000000000000f0'), 'DefunctCo',   0, 0, 0.00, NULL),  -- disbanded firm of this name
  (900015, 'GOVERNMENT', UNHEX('d1a7da7a0000400080000000000000f0'), 'Twice',       0, 0, 0.00, NULL),
  (900016, 'GOVERNMENT', UNHEX('d1a7da7a0000400080000000000000f0'), 'twice',       0, 0, 0.00, NULL),  -- duplicate government name
  (900017, 'GOVERNMENT', UNHEX('d1a7da7a0000400080000000000000f0'), 'OldShop',     1, 0, 0.00, NULL),  -- archived; player and disbanded firm of this name
  -- Plugin wallet whose label is a player's name.
  (900020, 'SYSTEM',     UNHEX('d1a7da7a0000400080000000000000f1'), 'Ghost',       0, 0, 0.00, 'seedplugin'),
  -- Business accounts: the same label in two firms, and a label that is a player's name.
  (900030, 'BUSINESS',   UNHEX('d1a7da7a000040008000000000000001'), 'Clash Corporate Account',   0, 0, 0.00, NULL),
  (900031, 'BUSINESS',   UNHEX('d1a7da7a000040008000000000000001'), 'Main',                      0, 0, 0.00, NULL),
  (900032, 'BUSINESS',   UNHEX('d1a7da7a000040008000000000000001'), 'Main',                      0, 0, 0.00, NULL),
  (900033, 'BUSINESS',   UNHEX('d1a7da7a000040008000000000000001'), 'Rival',                     0, 0, 0.00, NULL),
  (900034, 'BUSINESS',   UNHEX('d1a7da7a000040008000000000000003'), 'OldShop Corporate Account', 1, 0, 0.00, NULL),
  (900035, 'BUSINESS',   UNHEX('d1a7da7a000040008000000000000001'), 'Detached',                  0, 0, 0.00, NULL); -- unlinked from its firm

-- ---------------------------------------------------------------------------
-- Firms
-- ---------------------------------------------------------------------------
INSERT INTO firm (firm_id, display_name, proprietor_uuid_bin, default_account_id, is_archived, name_released) VALUES
  (900001, 'Clash',         UNHEX('d1a7da7a000040008000000000000001'), 900030, 0, 0),  -- named after its own proprietor
  (900002, 'Rival',         UNHEX('d1a7da7a000040008000000000000001'), 900031, 0, 0),  -- named after another player
  (900003, 'OldShop',       UNHEX('d1a7da7a000040008000000000000003'), 900034, 1, 0),  -- disbanded, name still reserved
  (900004, 'Clash',         UNHEX('d1a7da7a000040008000000000000002'), NULL,   1, 1),  -- disbanded and released; a live firm reuses the name
  (900005, 'MegaCorp',      UNHEX('d1a7da7a000040008000000000000001'), 900032, 0, 0),  -- government account and player of this name
  (900006, 'DefunctCo',     UNHEX('d1a7da7a000040008000000000000003'), NULL,   1, 0),  -- disbanded; a government account has the name
  (900007, 'Trail ',        UNHEX('d1a7da7a000040008000000000000007'), NULL,   0, 0),  -- trailing space
  (900008, ' LeadCo',       UNHEX('d1a7da7a000040008000000000000001'), NULL,   0, 0),  -- leading space
  (900009, '',              UNHEX('d1a7da7a000040008000000000000001'), NULL,   0, 0),  -- blank
  (900010, 'Zoë',           UNHEX('d1a7da7a00004000800000000000000a'), NULL,   0, 0),  -- equals player 'Zoe'
  (900011, 'MixedCase',     UNHEX('d1a7da7a00004000800000000000000b'), NULL,   0, 0),  -- equals player 'mixedcase'
  (900012, 'NoDirectoryCo', UNHEX('d1a7da7a00004000800000000000000e'), NULL,   0, 0);  -- proprietor has no economy_players row

INSERT INTO firm_accounts (firm_id, account_id, removed_at, shop_alias) VALUES
  (900001, 900030, NULL, 'DefunctCo'),            -- alias equal to a disbanded firm's and a government account's name
  (900002, 900031, NULL, 'Ghost'),                -- alias equal to a player's name
  (900005, 900032, NULL, NULL),
  (900002, 900033, NULL, NULL),
  (900003, 900034, NULL, NULL),
  (900001, 900035, '2026-01-01 00:00:00', NULL);  -- link removed

INSERT INTO firm_shop_alias_reservations (alias, account_id) VALUES
  ('DefunctCo', 900030),
  ('Ghost',     900031),
  ('OldShop',   900033);                          -- historical alias: a player's and a disbanded firm's name

-- A pre-Treasury government identity already routed to its government account.
INSERT INTO account_redirects (redirect_uuid_bin, account_id, note) VALUES
  (UNHEX('d1a7da7a000040008000000000000004'), 900011, 'dirty-data seed');

-- ---------------------------------------------------------------------------
-- Money: balances reach account_balances_mat through the posting triggers.
-- ---------------------------------------------------------------------------
INSERT INTO ledger_txns (txn_id, message, initiator_uuid_bin, plugin_system) VALUES
  (900001, 'Dirty-data seed: opening balances',             UNHEX('d1a7da7a0000400080000000000000f0'), 'seed'),
  (900002, 'Dirty-data seed: payment into a legacy wallet', UNHEX('d1a7da7a000040008000000000000001'), 'seed');

INSERT INTO ledger_postings (txn_id, account_id, amount) VALUES
  (900001, 900010, -6250.50),
  (900001, 900001,  1000.00),
  (900001, 900005,   250.50),
  (900001, 900030,  5000.00),
  (900002, 900001,   -75.25),
  (900002, 900004,    75.25);
