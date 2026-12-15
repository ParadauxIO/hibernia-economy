UPDATE feature_flags SET enabled=1 WHERE name IN ('treasury.government_api_keys','business.direct_debits');
INSERT INTO direct_debit_mandate
(mandate_id,firm_id,payee_account_id,payer_account_id,payer_uuid_bin,kind,period,cap,reference,status,proposed_by_uuid_bin,proposed_at,expires_at,accepted_at)
SELECT 12,1,3,1,owner_uuid_bin,'ON_DEMAND','MONTHLY',100,'Club dues','ACTIVE',owner_uuid_bin,UTC_TIMESTAMP(),UTC_TIMESTAMP()+INTERVAL 7 DAY,UTC_TIMESTAMP()
FROM accounts WHERE account_id=1;
INSERT INTO direct_debit_collection
(mandate_id,period_start,amount,status,attempts,initiator_uuid_bin,created_at,updated_at)
SELECT 12,DATE_FORMAT(UTC_DATE(),'%Y-%m-01'),12.34,'COLLECTED',1,owner_uuid_bin,UTC_TIMESTAMP(),UTC_TIMESTAMP() FROM accounts WHERE account_id=1;
INSERT INTO direct_debit_collection
(mandate_id,period_start,amount,status,attempts,initiator_uuid_bin,created_at,updated_at)
SELECT 12,DATE_FORMAT(UTC_DATE(),'%Y-%m-01'),10,'RESERVED',1,owner_uuid_bin,UTC_TIMESTAMP()-INTERVAL 6 MINUTE,UTC_TIMESTAMP()-INTERVAL 6 MINUTE FROM accounts WHERE account_id=1;
INSERT INTO api_keys (key_id,key_type,account_id,owner_uuid_bin,jwt_id,expires_at)
SELECT 17,'GOVERNMENT',5,owner_uuid_bin,UUID(),UTC_TIMESTAMP()+INTERVAL 180 DAY FROM accounts WHERE account_id=1;
INSERT INTO government_key_policy (key_id, payment_limit, daily_limit, spent_day, spent) VALUES (17,25,100,UTC_DATE(),20);
INSERT INTO government_key_payment (key_id,txn_id,amount,paid_at) VALUES (17,1,20,UTC_TIMESTAMP());
