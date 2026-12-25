-- ADT-248: record the tax classification of a ledger transaction when the tax is
-- collected, in a narrow side table, instead of deriving it from message text.
-- The table starts empty and nothing reads it; Treasury writes to it only while
-- the flag treasury.tax_side_table is on, so applying this migration changes no
-- behaviour. ledger_txns and its tax_kind column are untouched: redefining that
-- indexed virtual column rebuilds the largest table in the schema.
--
-- settlement_time is copied from ledger_txns when the tax is collected; a hand
-- correction to ledger_txns.settlement_time must update this table too. There
-- is no trigger.
--
-- tax_kind takes the values ledger_txns.tax_kind produces: personal, corporate,
-- income, sales. bracket_key is the collection-time bracket, floor:ceiling:rate
-- (ceiling * when open-ended), or NULL when the tax has no bracket.
CREATE TABLE ledger_txn_tax (
    txn_id          BIGINT UNSIGNED NOT NULL,
    tax_kind        VARCHAR(9)      NOT NULL,
    bracket_key     VARCHAR(255)    NULL,
    settlement_time TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (txn_id),
    KEY idx_ledger_txn_tax_kind_time (tax_kind, settlement_time),
    CONSTRAINT fk_txn_tax_txn FOREIGN KEY (txn_id) REFERENCES ledger_txns (txn_id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO feature_flags (name, description)
VALUES ('treasury.tax_side_table', 'Record each collected tax in ledger_txn_tax at collection time. Nothing reads the table yet; backfill history before moving readers to it')
ON DUPLICATE KEY UPDATE name = VALUES(name);
