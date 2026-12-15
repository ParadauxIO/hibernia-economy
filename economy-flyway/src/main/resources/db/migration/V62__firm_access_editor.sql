-- One transactional command for Business and the Explorer REST adapter.
-- Caller supplies the transaction. Web saves always require a revision.
INSERT IGNORE INTO feature_flags(name,description,enabled) VALUES
 ('business.role_edits','Enable firm role changes after all PAR-575 consumers have been upgraded.',0);

DELIMITER $$
CREATE OR REPLACE PROCEDURE change_firm_role(
 IN p_firm INT, IN p_actor BINARY(16), IN p_op VARCHAR(16), IN p_name VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
 IN p_new VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci, IN p_rank INT, IN p_actions TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci, IN p_revision BIGINT
)
BEGIN
 DECLARE owner_id BINARY(16);
 DECLARE target, top_rank, old_rank INT;
 DECLARE previous TEXT;
 IF NOT EXISTS(SELECT 1 FROM feature_flags WHERE name='business.role_edits' AND enabled=1)
 THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Role editing is paused for maintenance'; END IF;
 SELECT proprietor_uuid_bin INTO owner_id FROM firm WHERE firm_id=p_firm AND is_archived=0 FOR UPDATE;
 IF owner_id IS NULL OR p_actor IS NULL OR (owner_id<>p_actor AND NOT EXISTS (
   SELECT 1 FROM firm_employee_actions WHERE firm_id=p_firm AND subject_uuid_bin=p_actor AND permission='roles.manage'
 )) THEN SIGNAL SQLSTATE '45001' SET MESSAGE_TEXT='Role editing permission required'; END IF;
 IF p_revision IS NOT NULL AND p_revision<>(SELECT COALESCE(MAX(id),0) FROM firm_access_history WHERE firm_id=p_firm)
 THEN SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='Access changed. Reload before saving'; END IF;
 IF p_name IS NULL OR TRIM(p_name)='' OR (p_op IN ('SAVE','RENAME') AND (p_new IS NULL OR TRIM(p_new)=''))
 THEN SIGNAL SQLSTATE '45003' SET MESSAGE_TEXT='A role name is required'; END IF;

 SELECT MIN(rank_order) INTO top_rank FROM firm_role WHERE firm_id=p_firm AND deleted_at IS NULL;
 SELECT role_id,rank_order INTO target,old_rank FROM firm_role
 WHERE firm_id=p_firm AND name=p_name AND deleted_at IS NULL FOR UPDATE;
 IF p_op='CREATE' AND target IS NOT NULL THEN SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='Role already exists'; END IF;
 IF p_op<>'CREATE' AND target IS NULL THEN SIGNAL SQLSTATE '45004' SET MESSAGE_TEXT='Role not found'; END IF;
 IF p_op IN ('CREATE','SAVE') THEN
   IF p_rank IS NULL OR p_rank<1 OR (p_op='SAVE' AND old_rank=top_rank AND p_rank<>old_rank)
      OR (p_rank<=top_rank AND (p_op='CREATE' OR old_rank<>top_rank))
   THEN SIGNAL SQLSTATE '45003' SET MESSAGE_TEXT='The proprietor rank is reserved'; END IF;
   UPDATE firm_role SET rank_order=-role_id WHERE firm_id=p_firm AND deleted_at IS NOT NULL AND rank_order=p_rank;
 END IF;
 IF p_op='CREATE' THEN
   SELECT role_id INTO target FROM firm_role WHERE firm_id=p_firm AND name=p_name AND deleted_at IS NOT NULL;
   IF target IS NULL THEN
     INSERT INTO firm_role(firm_id,name,rank_order) VALUES(p_firm,p_name,p_rank);
     SET target=LAST_INSERT_ID();
   ELSE
     IF EXISTS(SELECT 1 FROM firm_employee WHERE role_id=target AND left_at IS NULL)
     THEN SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='Reassign existing employees first'; END IF;
     UPDATE firm_role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=target AND deleted_at IS NULL;
     UPDATE firm_role SET rank_order=p_rank,deleted_at=NULL WHERE role_id=target;
   END IF;
   INSERT INTO firm_role_permission(role_id,permission) VALUES(target,'DEFAULT') ON DUPLICATE KEY UPDATE deleted_at=NULL;
 END IF;
 SELECT COALESCE(GROUP_CONCAT(permission ORDER BY permission),'') INTO previous FROM firm_role_grants WHERE role_id=target;
 IF p_op='DELETE' THEN
   IF old_rank=top_rank OR EXISTS(SELECT 1 FROM firm_employee WHERE role_id=target AND left_at IS NULL)
   THEN SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='Cannot delete the proprietor or an occupied role'; END IF;
   UPDATE firm_role SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=target;
   UPDATE firm_role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=target AND deleted_at IS NULL;
 ELSEIF p_op IN ('SAVE','RENAME') THEN
   UPDATE firm_role SET name=TRIM(p_new),rank_order=IF(p_op='SAVE',p_rank,old_rank) WHERE role_id=target;
 ELSEIF p_op NOT IN ('CREATE','ADD','REMOVE') THEN
   SIGNAL SQLSTATE '45003' SET MESSAGE_TEXT='Unknown operation';
 END IF;
 IF p_op IN ('SAVE','ADD','REMOVE','CREATE') THEN
   IF p_actions IS NULL OR (p_actions='' AND p_op IN ('ADD','REMOVE')) OR
      (p_actions<>'' AND (SELECT COUNT(*) FROM firm_action WHERE FIND_IN_SET(permission,p_actions)) <>
        1+LENGTH(p_actions)-LENGTH(REPLACE(p_actions,',','')))
   THEN SIGNAL SQLSTATE '45003' SET MESSAGE_TEXT='Invalid permission selection'; END IF;
   IF p_op IN ('SAVE','REMOVE') THEN
     UPDATE firm_role_permission SET deleted_at=CURRENT_TIMESTAMP
     WHERE role_id=target AND deleted_at IS NULL AND permission<>'DEFAULT'
       AND (p_op='SAVE' OR FIND_IN_SET(permission,p_actions));
     IF p_op='REMOVE' AND ROW_COUNT()=0 THEN SIGNAL SQLSTATE '45004' SET MESSAGE_TEXT='Permission not present'; END IF;
   END IF;
   IF p_op<>'REMOVE' THEN
     INSERT INTO firm_role_permission(role_id,permission)
     SELECT target,permission FROM firm_action WHERE FIND_IN_SET(permission,p_actions)
     ON DUPLICATE KEY UPDATE deleted_at=NULL;
   END IF;
 END IF;
 INSERT INTO firm_access_history(firm_id,actor,operation,details)
 SELECT p_firm,p_actor,p_op,CONCAT(p_name,' (',COALESCE(old_rank,'new'),') [',previous,'] → ',
   IF(p_op='DELETE','deleted',CONCAT(COALESCE(p_new,p_name),' (',COALESCE(p_rank,old_rank),') [',
   COALESCE(GROUP_CONCAT(permission ORDER BY permission),''),']')))
 FROM firm_role_grants WHERE role_id=target;
END$$
DELIMITER ;
