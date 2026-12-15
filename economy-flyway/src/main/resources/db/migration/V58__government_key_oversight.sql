-- Optional ceilings in the account currency. Rotation preserves the key ID.
CREATE TABLE government_key_policy (
    key_id INT UNSIGNED PRIMARY KEY,
    payment_limit DECIMAL(19,2) NULL CHECK (payment_limit >= 0),
    daily_limit DECIMAL(19,2) NULL CHECK (daily_limit >= 0),
    revision INT NOT NULL DEFAULT 0,
    spent_day DATE NULL,
    last_payment_at DATETIME(3) NULL,
    spent DECIMAL(32,2) NOT NULL DEFAULT 0,
    last_used DATETIME(3) NULL
) ENGINE=InnoDB;

CREATE TABLE government_key_payment (
    txn_id BIGINT UNSIGNED PRIMARY KEY,
    key_id INT UNSIGNED NOT NULL,
    amount DECIMAL(19,2) NOT NULL,
    paid_at DATETIME(3) NOT NULL,
    KEY idx_gov_payment (key_id, paid_at, txn_id)
) ENGINE=InnoDB;

CREATE TABLE government_key_event (
    event_id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    key_id INT UNSIGNED NOT NULL,
    event_type VARCHAR(24) NOT NULL,
    owner_uuid_bin BINARY(16) NOT NULL,
    changed_at DATETIME(3) NOT NULL,
    KEY idx_gov_event (key_id, event_id)
) ENGINE=InnoDB;

-- Both Paper and REST rotate credentials. Never retain the JWT or its identifier.
CREATE TRIGGER gov_key_issued AFTER INSERT ON api_keys FOR EACH ROW
    INSERT INTO government_key_event (key_id, event_type, owner_uuid_bin, changed_at)
    SELECT NEW.key_id, 'Issued', NEW.owner_uuid_bin, UTC_TIMESTAMP(3)
    WHERE NEW.key_type = 'GOVERNMENT';

CREATE TRIGGER gov_key_changed AFTER UPDATE ON api_keys FOR EACH ROW
    INSERT INTO government_key_event (key_id, event_type, owner_uuid_bin, changed_at)
    SELECT NEW.key_id, IF(NEW.revoked, 'Revoked', 'Rotated'), NEW.owner_uuid_bin, UTC_TIMESTAMP(3)
    WHERE NEW.key_type = 'GOVERNMENT' AND (OLD.revoked <> NEW.revoked OR NOT (OLD.jwt_id <=> NEW.jwt_id));

INSERT IGNORE INTO explorer_role_permission (role_key, permission) VALUES ('admin', 'api_keys.limits');

CREATE TABLE government_key_limit_change (
    key_id INT UNSIGNED NOT NULL,
    revision INT NOT NULL,
    actor_uuid_bin BINARY(16) NOT NULL,
    payment_limit DECIMAL(19,2) NULL,
    daily_limit DECIMAL(19,2) NULL,
    reason VARCHAR(255) NOT NULL,
    changed_at DATETIME(3) NOT NULL,
    PRIMARY KEY (key_id, revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
