-- PAR-654: /treasury wrapped, a year-end recap for each player. Schema and flag
-- registration only. Nothing reads or writes the table until an operator has
-- seeded an edition with ops/wrapped and enabled 'treasury.wrapped'.
--
-- One frozen row per player and edition, where the edition is the calendar year
-- the recap looks back on. The operator script works each recap out once, from
-- the Explorer rollups and the ChestShop sale log, so Treasury reads one row by
-- primary key and does no ledger work. Apart from opened_at the rows are derived
-- data and hold no source of truth: an edition can be deleted and seeded again.
--
--   facts      the figures the recap was built from, so the wording can be
--              rendered again without recomputing them;
--   captions   the closing lines a language model wrote for this player, with
--              placeholders where the figures go. NULL when the player gets the
--              fixed lines instead;
--   recap      the screens Treasury shows, already worded and formatted. Wording
--              changes are a re-run of the script, not a plugin release;
--   opened_at  when the player first opened the recap in game. Treasury sets it
--              once and the script never changes it, so the login reminder can
--              stop for players who have seen theirs.
--
-- account_id is the PERSONAL account that was summarised. It is deliberately not
-- a foreign key: the recap is a record of the year and must not block, or be
-- removed by, a later change to the account.
--
-- IF NOT EXISTS and ON DUPLICATE KEY keep both statements safe to run twice.
-- MariaDB commits DDL as it goes, so without them a retry after a failure in the
-- second statement would stop on the first.
CREATE TABLE IF NOT EXISTS treasury_wrapped (
    player_uuid_bin BINARY(16)        NOT NULL,
    edition         SMALLINT UNSIGNED NOT NULL,
    account_id      INT UNSIGNED      NOT NULL,
    facts           LONGTEXT          NOT NULL CHECK (JSON_VALID(facts)),
    captions        LONGTEXT          NULL CHECK (captions IS NULL OR JSON_VALID(captions)),
    recap           LONGTEXT          NOT NULL CHECK (JSON_VALID(recap)),
    built_at        TIMESTAMP(3)      NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    opened_at       TIMESTAMP(3)      NULL DEFAULT NULL,
    PRIMARY KEY (player_uuid_bin, edition),
    KEY idx_tw_edition (edition)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO feature_flags (name, description)
VALUES ('treasury.wrapped', 'Enable /treasury wrapped, the year-end recap, and its login reminder. Seed the edition with ops/wrapped before enabling')
ON DUPLICATE KEY UPDATE name = VALUES(name);
