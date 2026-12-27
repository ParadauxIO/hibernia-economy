-- ADT-310: a single-row watermark for the Treasury task that announces ledger
-- transactions written by sources other than the in-game plugins (the REST API).
-- The table starts empty and nothing reads it unless the flag below is on, so
-- applying this migration changes no behaviour. The task creates the row the first
-- time it runs with the flag on, at the newest ledger transaction, so history is
-- never announced late.
CREATE TABLE external_announcement_cursor (
    id          TINYINT         NOT NULL,
    last_txn_id BIGINT UNSIGNED NOT NULL,
    updated_at  TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    CONSTRAINT chk_external_announcement_cursor_single CHECK (id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO feature_flags (name, description)
VALUES ('treasury.external_announcements', 'Treasury announces ledger transactions written by the REST API: API fines to the fines Discord channel and to the fined player, and incoming transfers to the recipient in game')
ON DUPLICATE KEY UPDATE name = VALUES(name);
