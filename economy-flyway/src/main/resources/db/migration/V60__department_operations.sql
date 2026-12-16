-- A notice has no ledger effect until paid. Existing in-game fines are
-- already settled at issue time and keep their original refund workflow.
CREATE TABLE government_fine_notice (
    notice_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    gov_account_id INT UNSIGNED NOT NULL REFERENCES accounts(account_id),
    player_uuid_bin BINARY(16) NOT NULL,
    amount DECIMAL(19,2) NOT NULL CHECK (amount>0),
    reason VARCHAR(200) NOT NULL,
    issued_by_uuid_bin BINARY(16) NOT NULL,
    issued_at DATETIME NOT NULL,
    api_key_id INT UNSIGNED NOT NULL,
    request_id VARBINARY(100) NOT NULL,
    cancelled_at DATETIME NULL,
    fine_id BIGINT UNSIGNED NULL UNIQUE REFERENCES government_fines(fine_id),
    UNIQUE KEY uq_notice (api_key_id,request_id),
    KEY idx_notice_player (player_uuid_bin,notice_id),
    KEY idx_notice_department (gov_account_id,notice_id)
) ENGINE=InnoDB;

CREATE TABLE government_payroll (
    gov_account_id INT UNSIGNED NOT NULL REFERENCES accounts(account_id),
    player_uuid_bin BINARY(16) NOT NULL,
    amount DECIMAL(19,2) NOT NULL CHECK (amount>0),
    updated_at DATETIME NOT NULL,
    api_key_id INT UNSIGNED NOT NULL,
    PRIMARY KEY (gov_account_id,player_uuid_bin)
) ENGINE=InnoDB;

CREATE TABLE government_payroll_payment (
    gov_account_id INT UNSIGNED NOT NULL REFERENCES accounts(account_id),
    request_id VARBINARY(100) NOT NULL,
    player_uuid_bin BINARY(16) NOT NULL,
    amount DECIMAL(19,2) NOT NULL,
    txn_id BIGINT UNSIGNED NOT NULL UNIQUE REFERENCES ledger_txns(txn_id),
    paid_at DATETIME NOT NULL,
    api_key_id INT UNSIGNED NOT NULL,
    PRIMARY KEY (gov_account_id,request_id),
    KEY idx_department_payments (gov_account_id,txn_id)
) ENGINE=InnoDB;
