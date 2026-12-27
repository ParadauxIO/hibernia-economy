-- PAR-657: /firm wrapped, a year-end recap for each firm. Schema and flag registration
-- only. Nothing reads or writes these tables until an operator has seeded an edition
-- with ops/wrapped and enabled 'business.wrapped'.
--
-- The firm counterpart of treasury_wrapped (V68): one frozen row per firm and edition,
-- where the edition is the calendar year the recap looks back on. The operator script
-- works each recap out once from the Explorer rollups and the ChestShop sale log, so
-- the Business plugin reads one row by primary key and does no ledger work. The
-- columns mean what they mean in treasury_wrapped:
--
--   facts      the figures the recap was built from, so the wording can be rendered
--              again without recomputing them;
--   captions   the closing lines a language model wrote for this firm, with
--              placeholders where the figures go. NULL when the firm gets the fixed
--              lines instead;
--   recap      the screens the plugin shows, already worded and formatted;
--   built_at   when the row last changed. The login reminder stops two weeks after it.
--
-- The rows are derived data and hold no source of truth: an edition can be deleted
-- and seeded again. Only the firm's own accounts are summarised. A firm's money is
-- not its proprietor's or its employees', and no figure here is added to a player's.
--
-- A firm's recap is read by everyone currently employed there, so whether it has been
-- opened is recorded per reader, in business_wrapped_opened. The script never writes
-- that table, so reseeding an edition does not start the reminders again for players
-- who have already read it.
--
-- firm_id is deliberately not a foreign key, in either table: the recap is a record of
-- the year and must not block, or be removed by, a later change to the firm.
--
-- IF NOT EXISTS and ON DUPLICATE KEY keep every statement safe to run twice. MariaDB
-- commits DDL as it goes, so without them a retry after a failure part-way would stop
-- on the first statement.
CREATE TABLE IF NOT EXISTS business_wrapped (
    firm_id    INT               NOT NULL,
    edition    SMALLINT UNSIGNED NOT NULL,
    facts      LONGTEXT          NOT NULL CHECK (JSON_VALID(facts)),
    captions   LONGTEXT          NULL CHECK (captions IS NULL OR JSON_VALID(captions)),
    recap      LONGTEXT          NOT NULL CHECK (JSON_VALID(recap)),
    built_at   TIMESTAMP(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (firm_id, edition),
    KEY idx_bw_edition (edition)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS business_wrapped_opened (
    firm_id         INT               NOT NULL,
    edition         SMALLINT UNSIGNED NOT NULL,
    player_uuid_bin BINARY(16)        NOT NULL,
    opened_at       TIMESTAMP(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (firm_id, edition, player_uuid_bin),
    KEY idx_bwo_player (player_uuid_bin, edition)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO feature_flags (name, description)
VALUES ('business.wrapped', 'Enable /firm wrapped, the year-end recap for each firm, and its login reminder. Seed the edition with ops/wrapped before enabling')
ON DUPLICATE KEY UPDATE name = VALUES(name);
