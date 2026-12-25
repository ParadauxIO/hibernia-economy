-- Guard triggers that make the ledger append-only when the flag
-- treasury.ledger_append_only is enabled. The flag is registered disabled, so
-- applying this migration changes no behaviour: every trigger reads the flag
-- and returns immediately while it is off (or missing).
--
-- A delete of a ledger_txns row cascades to its postings through fk_post_txn.
-- InnoDB does not fire triggers for rows changed by a cascading foreign key, so
-- account_balances_mat would keep the removed postings. The guards below refuse
-- the delete first. Postings may not be deleted, and their account, transaction
-- or amount may not change; every other column stays updatable. UPDATE on
-- ledger_txns stays unguarded because settlement updates depend on it.
DELIMITER $$
INSERT INTO feature_flags (name, description)
VALUES ('treasury.ledger_append_only', 'Refuse DELETE on ledger_txns and ledger_postings, and changes to the account, transaction or amount of a posting. Turn it off to run a hand correction')
ON DUPLICATE KEY UPDATE name = VALUES(name)$$

DROP TRIGGER IF EXISTS trg_txns_append_only_bd$$
CREATE TRIGGER trg_txns_append_only_bd BEFORE DELETE ON ledger_txns FOR EACH ROW
BEGIN
    DECLARE live INT DEFAULT 0;
    SELECT enabled INTO live FROM feature_flags WHERE name = 'treasury.ledger_append_only' LOCK IN SHARE MODE;
    IF live = 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'The ledger is append-only: ledger_txns rows cannot be deleted';
    END IF;
END$$

DROP TRIGGER IF EXISTS trg_postings_append_only_bd$$
CREATE TRIGGER trg_postings_append_only_bd BEFORE DELETE ON ledger_postings FOR EACH ROW
BEGIN
    DECLARE live INT DEFAULT 0;
    SELECT enabled INTO live FROM feature_flags WHERE name = 'treasury.ledger_append_only' LOCK IN SHARE MODE;
    IF live = 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'The ledger is append-only: ledger_postings rows cannot be deleted';
    END IF;
END$$

DROP TRIGGER IF EXISTS trg_postings_append_only_bu$$
CREATE TRIGGER trg_postings_append_only_bu BEFORE UPDATE ON ledger_postings FOR EACH ROW
BEGIN
    DECLARE live INT DEFAULT 0;
    IF NOT (NEW.account_id <=> OLD.account_id AND NEW.txn_id <=> OLD.txn_id AND NEW.amount <=> OLD.amount) THEN
        SELECT enabled INTO live FROM feature_flags WHERE name = 'treasury.ledger_append_only' LOCK IN SHARE MODE;
        IF live = 1 THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'The ledger is append-only: a posting account, transaction or amount cannot change';
        END IF;
    END IF;
END$$
DELIMITER ;
