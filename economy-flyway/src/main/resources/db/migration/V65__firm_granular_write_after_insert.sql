-- On MariaDB 11.4.5, any BEFORE INSERT trigger on firm_node_grant turns every
-- row after the first of an INSERT ... SELECT into NULLs. INSERT IGNORE then
-- drops them, so a legacy bundle mirrored only one of its actions. Run the same
-- guard after the insert: a SIGNAL still fails the statement and rolls the row back.
DELIMITER $$
DROP TRIGGER IF EXISTS firm_granular_write$$
CREATE TRIGGER firm_granular_write AFTER INSERT ON firm_node_grant FOR EACH ROW
BEGIN
 DECLARE live INT DEFAULT 0;
 IF NEW.source='DIRECT' THEN
   SELECT enabled INTO live FROM feature_flags WHERE name='business.permissions.enabled' LOCK IN SHARE MODE;
   IF live<>1 THEN SIGNAL SQLSTATE '45005' SET MESSAGE_TEXT='Granular permissions are disabled'; END IF;
   INSERT IGNORE INTO firm_access_cutover(version) VALUES(2);
 END IF;
END$$
DELIMITER ;
