-- One transactional command for Business and the Explorer REST adapter.
-- Caller supplies the transaction. Web saves always require a revision.
INSERT IGNORE INTO feature_flags(name,description,enabled) VALUES
 ('business.role_edits','Enable firm role changes after all PAR-575 consumers have been upgraded.',0);

DELIMITER $$
-- A granular grant can no longer be represented safely by the old bundles.
-- Lock the enforcement flag in the same transaction as the first such write.
CREATE OR REPLACE TRIGGER firm_granular_write BEFORE INSERT ON firm_node_grant FOR EACH ROW
BEGIN
 DECLARE live INT DEFAULT 0;
 IF NEW.source='DIRECT' THEN
   SELECT enabled INTO live FROM feature_flags WHERE name='business.permissions.enabled' LOCK IN SHARE MODE;
   IF live<>1 THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Granular permissions are disabled'; END IF;
   INSERT IGNORE INTO firm_access_cutover(version) VALUES(2);
 END IF;
END$$

CREATE OR REPLACE TRIGGER firm_guard_rollback BEFORE UPDATE ON feature_flags FOR EACH ROW
BEGIN
 IF OLD.name='business.permissions.enabled' AND (NEW.enabled=0 OR NEW.name<>OLD.name)
    AND EXISTS(SELECT 1 FROM firm_access_cutover WHERE version=2 LOCK IN SHARE MODE)
 THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Granular grants committed. Pause business.role_edits instead'; END IF;
END$$
CREATE OR REPLACE TRIGGER firm_guard_delete BEFORE DELETE ON feature_flags FOR EACH ROW
BEGIN
 IF OLD.name='business.permissions.enabled'
    AND EXISTS(SELECT 1 FROM firm_access_cutover WHERE version=2 LOCK IN SHARE MODE)
 THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Cannot remove enforcement after granular edits'; END IF;
END$$

CREATE OR REPLACE PROCEDURE change_firm_role(
 IN p_firm INT, IN p_actor BINARY(16), IN p_op VARCHAR(16), IN p_name VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci,
 IN p_new VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci, IN p_rank INT, IN p_actions TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci, IN p_revision BIGINT
)
BEGIN
 DECLARE owner_id BINARY(16);
 DECLARE target, top_rank, old_rank INT;
 DECLARE previous TEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
 DECLARE live, editing INT DEFAULT 0;
 DECLARE legacy_bundle VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
 SELECT enabled INTO live FROM feature_flags WHERE name='business.permissions.enabled' LOCK IN SHARE MODE;
 SELECT enabled INTO editing FROM feature_flags WHERE name='business.role_edits' LOCK IN SHARE MODE;
 -- Existing Minecraft commands still operate on legacy bundles before enforcement.
 -- Web writes always carry a revision and require both switches.
 IF (live=1 AND editing=0) OR (live=0 AND (p_revision IS NOT NULL OR p_op='SAVE'))
 THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Role editing is paused for maintenance'; END IF;
 SELECT proprietor_uuid_bin INTO owner_id FROM firm WHERE firm_id=p_firm AND is_archived=0 FOR UPDATE;
 IF owner_id IS NULL OR p_actor IS NULL OR (owner_id<>p_actor AND NOT EXISTS (
   SELECT 1 FROM firm_employee e JOIN firm_role r ON r.role_id=e.role_id AND r.firm_id=e.firm_id
   JOIN firm_active_permission g ON r.role_id=g.role_id
   WHERE e.firm_id=p_firm AND e.player_uuid_bin=p_actor AND e.left_at IS NULL AND r.deleted_at IS NULL
     AND g.permission=IF(live=1,_utf8mb4'roles.manage',_utf8mb4'ADMIN') COLLATE utf8mb4_unicode_ci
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
     DELETE FROM firm_node_grant WHERE role_id=target;
     UPDATE firm_role SET rank_order=p_rank,deleted_at=NULL WHERE role_id=target;
   END IF;
   INSERT INTO firm_role_permission(role_id,permission) VALUES(target,'DEFAULT') ON DUPLICATE KEY UPDATE deleted_at=NULL;
 END IF;
 SELECT COALESCE(GROUP_CONCAT(permission ORDER BY permission),'') INTO previous FROM firm_role_grants WHERE role_id=target;
 IF p_op='DELETE' THEN
   IF old_rank=top_rank OR EXISTS(SELECT 1 FROM firm_employee WHERE role_id=target AND left_at IS NULL)
   THEN SIGNAL SQLSTATE '45002' SET MESSAGE_TEXT='Cannot delete the proprietor or an occupied role'; END IF;
   DELETE FROM firm_node_grant WHERE role_id=target;
   UPDATE firm_role SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=target;
   UPDATE firm_role_permission SET deleted_at=CURRENT_TIMESTAMP WHERE role_id=target AND deleted_at IS NULL;
 ELSEIF p_op IN ('SAVE','RENAME') THEN
   UPDATE firm_role SET name=TRIM(p_new),rank_order=IF(p_op='SAVE',p_rank,old_rank) WHERE role_id=target;
 ELSEIF p_op NOT IN ('CREATE','ADD','REMOVE') THEN
   SIGNAL SQLSTATE '45003' SET MESSAGE_TEXT='Unknown operation';
 END IF;
 IF live=0 AND p_op IN ('ADD','REMOVE') THEN
   SELECT bundle INTO legacy_bundle FROM firm_bundle_nodes GROUP BY bundle
    HAVING GROUP_CONCAT(permission ORDER BY permission) COLLATE utf8mb4_unicode_ci=p_actions LIMIT 1;
   IF legacy_bundle IS NULL THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Use a legacy bundle until rollout'; END IF;
   IF p_op='ADD' THEN
     INSERT INTO firm_role_permission(role_id,permission) VALUES(target,legacy_bundle)
     ON DUPLICATE KEY UPDATE deleted_at=NULL;
   ELSE
     UPDATE firm_role_permission SET deleted_at=CURRENT_TIMESTAMP
      WHERE role_id=target AND permission=legacy_bundle AND deleted_at IS NULL;
     IF ROW_COUNT()=0 THEN SIGNAL SQLSTATE '45004' SET MESSAGE_TEXT='Permission not present'; END IF;
   END IF;
 ELSEIF live=1 AND p_op IN ('SAVE','ADD','REMOVE','CREATE') THEN
   IF p_actions IS NULL OR (p_actions='' AND p_op IN ('ADD','REMOVE')) OR
      (p_actions<>'' AND (SELECT COUNT(*) FROM firm_action WHERE FIND_IN_SET(permission,p_actions)) <>
        1+LENGTH(p_actions)-LENGTH(REPLACE(p_actions,',','')))
   THEN SIGNAL SQLSTATE '45003' SET MESSAGE_TEXT='Invalid permission selection'; END IF;
   IF p_op='REMOVE' AND NOT EXISTS(SELECT 1 FROM firm_role_grants WHERE role_id=target AND FIND_IN_SET(permission,p_actions))
   THEN SIGNAL SQLSTATE '45004' SET MESSAGE_TEXT='Permission not present'; END IF;
   -- Freeze this role on the first granular edit, including removal of its last grant.
   INSERT IGNORE INTO firm_access_cutover(version) VALUES(2);
   UPDATE firm_role_permission SET deleted_at=CURRENT_TIMESTAMP
     WHERE role_id=target AND deleted_at IS NULL AND permission<>'DEFAULT';
   DELETE FROM firm_node_grant WHERE role_id=target;
   INSERT INTO firm_node_grant(role_id,source,permission)
   SELECT target,'DIRECT',permission FROM firm_action WHERE
     CASE p_op WHEN 'ADD' THEN FIND_IN_SET(permission,previous) OR FIND_IN_SET(permission,p_actions)
               WHEN 'REMOVE' THEN FIND_IN_SET(permission,previous) AND NOT FIND_IN_SET(permission,p_actions)
               ELSE FIND_IN_SET(permission,p_actions) END;
 END IF;
 INSERT INTO firm_access_history(firm_id,actor,operation,details)
 SELECT p_firm,p_actor,p_op,CONCAT(p_name,' (',COALESCE(old_rank,'new'),') [',previous,'] → ',
   IF(p_op='DELETE','deleted',CONCAT(COALESCE(p_new,p_name),' (',COALESCE(p_rank,old_rank),') [',
   COALESCE(GROUP_CONCAT(permission ORDER BY permission),''),']')))
 FROM firm_role_grants WHERE role_id=target;
END$$
DELIMITER ;
