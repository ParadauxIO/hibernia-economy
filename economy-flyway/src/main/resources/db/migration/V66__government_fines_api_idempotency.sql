-- API fines collect at issue time like in-game fines (PAR-612), so the payable-notice table is retired.
-- The Idempotency-Key now lives on the fine itself; NULLs (in-game fines) never collide.
ALTER TABLE government_fines
    ADD COLUMN api_key_id INT UNSIGNED NULL,
    ADD COLUMN request_id VARBINARY(100) NULL,
    ADD UNIQUE KEY uq_fines_api_request (api_key_id, request_id);

UPDATE government_fines f
  JOIN government_fine_notice n ON n.fine_id = f.fine_id
   SET f.api_key_id = n.api_key_id, f.request_id = n.request_id;

DROP TABLE government_fine_notice;
