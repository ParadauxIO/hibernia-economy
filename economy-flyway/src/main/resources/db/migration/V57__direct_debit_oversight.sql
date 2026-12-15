-- Append only. Existing mandates and disabled deployments retain their states.
ALTER TABLE direct_debit_mandate MODIFY status
    ENUM('PENDING','ACTIVE','SUSPENDED','CANCELLED','REJECTED','EXPIRED','HELD')
    NOT NULL DEFAULT 'PENDING';

ALTER TABLE direct_debit_collection ADD KEY idx_ddc_updated (updated_at, collection_id);

CREATE TABLE direct_debit_intervention (
    intervention_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    mandate_id BIGINT NOT NULL,
    actor_uuid_bin BINARY(16) NOT NULL,
    previous_status VARCHAR(16) NOT NULL,
    new_status VARCHAR(16) NOT NULL,
    reason VARCHAR(255) NOT NULL,
    changed_at DATETIME(3) NOT NULL,
    KEY idx_intervention_mandate (mandate_id, intervention_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO explorer_role_permission (role_key, permission) VALUES
    ('admin', 'direct_debits.read'), ('admin', 'direct_debits.manage');
