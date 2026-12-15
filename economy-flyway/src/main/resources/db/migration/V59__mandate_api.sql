-- A NULL firm denotes a government payee. Keep the existing firm/payer
-- uniqueness and enforce the equivalent constraint per department.
ALTER TABLE direct_debit_mandate
    MODIFY firm_id INT NULL,
    ADD government_pending INT UNSIGNED GENERATED ALWAYS AS
        (IF(firm_id IS NULL AND status='PENDING',payee_account_id,NULL)) VIRTUAL,
    ADD UNIQUE KEY uq_pending_department (government_pending,payer_uuid_bin),
    ADD api_key_id INT UNSIGNED NULL,
    ADD request_id VARBINARY(100) NULL,
    ADD UNIQUE KEY uq_proposal_request (api_key_id,request_id),
    ADD KEY idx_department (payee_account_id,mandate_id);

ALTER TABLE direct_debit_collection
    ADD request_id VARBINARY(100) NULL,
    ADD queued BOOLEAN NOT NULL DEFAULT FALSE,
    ADD UNIQUE KEY uq_charge_request (mandate_id,request_id),
    ADD KEY idx_charge_queue (queued,collection_id);

-- Opt-in. Use the existing durable retry queue for events without a ledger txn.
ALTER TABLE webhook_subscription ADD debit_events BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE webhook_delivery
    MODIFY txn_id BIGINT UNSIGNED NULL,
    ADD debit_event VARCHAR(32) NULL,
    ADD mandate_id BIGINT NULL,
    ADD collection_id BIGINT NULL;

CREATE TRIGGER debit_status_event AFTER UPDATE ON direct_debit_mandate FOR EACH ROW
    INSERT INTO webhook_delivery (subscription_id,account_id,debit_event,mandate_id)
    SELECT s.subscription_id,NEW.payee_account_id,
        CASE WHEN NEW.status='ACTIVE' AND OLD.status='PENDING' THEN 'accepted'
             WHEN NEW.status='ACTIVE' THEN 'resumed'
             WHEN NEW.status='CANCELLED' AND NEW.ended_by_uuid_bin=NEW.payer_uuid_bin
                  AND NEW.end_reason='Cancelled by customer' THEN 'revoked'
             ELSE LOWER(NEW.status) END,NEW.mandate_id
    FROM webhook_subscription s
    WHERE OLD.status<>NEW.status AND s.active AND s.debit_events
      AND ((s.account_id=NEW.payee_account_id AND s.key_type=IF(NEW.firm_id IS NULL,'GOVERNMENT','BUSINESS'))
           OR s.firm_id=NEW.firm_id);

CREATE TRIGGER debit_collection_event AFTER UPDATE ON direct_debit_collection FOR EACH ROW
    INSERT INTO webhook_delivery (subscription_id,account_id,debit_event,mandate_id,collection_id)
    SELECT s.subscription_id,m.payee_account_id,LOWER(NEW.status),m.mandate_id,NEW.collection_id
    FROM direct_debit_mandate m JOIN webhook_subscription s
      ON ((s.account_id=m.payee_account_id AND s.key_type=IF(m.firm_id IS NULL,'GOVERNMENT','BUSINESS'))
           OR s.firm_id=m.firm_id)
    WHERE m.mandate_id=NEW.mandate_id AND OLD.status<>NEW.status
      AND NEW.status IN ('COLLECTED','FAILED') AND s.active AND s.debit_events;
