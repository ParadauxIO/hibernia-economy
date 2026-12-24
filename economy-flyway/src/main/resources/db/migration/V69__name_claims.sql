-- PAR-501: one namespace for player, firm and government account names.
--
-- Safe to merge (wiki/database.md, "Migrations must be safe to merge"). This
-- script adds two empty tables, two release flags (off), two procedures and
-- nine AFTER triggers. It reads no existing row and changes none, so it installs
-- whatever names the database already holds. While economy.name_claims is off, a
-- trigger that sees a name change reads that one flag row and stops. Neither
-- procedure is called and every write behaves as it did before this script.
--
--   economy.name_claims     record who holds each name as names are written, and
--                           log every write a shared namespace would refuse.
--                           Refuses nothing.
--   economy.name_namespace  also refuse a firm or government account that takes
--                           a held name. Has no effect unless name_claims is on.
--
-- Who holds a name: a player (economy_players.current_name, placeholders
-- excepted), a firm while its name is reserved (not archived-and-released), and
-- a GOVERNMENT account, archived or not. Names compare the way those tables
-- already compare their own (utf8mb4_unicode_ci), so case, accents and trailing
-- spaces do not make a name different. Personal, business and plugin account
-- labels and shop aliases are outside the namespace.
--
-- The rules, in both modes:
--   * A player is never refused. A player takes the name from a firm (logged as
--     DISPLACED, and the firm has to be renamed). A government account keeps its
--     name against a player (logged as KEPT).
--   * A firm or government account that asks for a held name is logged as
--     WOULD_REFUSE, or refused once economy.name_namespace is on.
--   * Only gaining a name is checked. A holder that already shares a name is
--     never stopped from changing anything else about itself.
--
-- name_claims is the arbiter between concurrent writers: two transactions that
-- want one name meet on its primary key. It is filled as names are written, not
-- by a backfill, so a missing row proves nothing. Before a claim stands, the
-- procedure looks the name up in the three source tables through their existing
-- indexes, which finds every holder written before recording started.

CREATE TABLE IF NOT EXISTS name_claims (
    name_key    VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    holder_kind ENUM('PLAYER','FIRM','GOVERNMENT') CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    -- PLAYER: HEX(player_uuid_bin). FIRM: firm_id. GOVERNMENT: account_id.
    holder_ref  VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    claimed_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (name_key),
    KEY idx_name_claims_holder (holder_kind, holder_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS name_claim_events (
    event_id      BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    name_key      VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    outcome       ENUM('WOULD_REFUSE','DISPLACED','KEPT') CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    -- Who asked for the name.
    claimant_kind ENUM('PLAYER','FIRM','GOVERNMENT') CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    claimant_ref  VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    -- Who already had it.
    holder_kind   ENUM('PLAYER','FIRM','GOVERNMENT') CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    holder_ref    VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (event_id),
    KEY idx_name_claim_events_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO feature_flags (name, description) VALUES
    ('economy.name_claims',
     'Record which player, firm or government account holds each name as names are written, and log every write that one shared namespace would refuse. Refuses nothing.'),
    ('economy.name_namespace',
     'Enforce one namespace for player, firm and government account names: a firm or government account cannot take a held name, and a player takes their name from a firm. Has no effect unless economy.name_claims is on.')
ON DUPLICATE KEY UPDATE name = VALUES(name);

DELIMITER $$

-- The holder (p_kind, p_ref) now uses p_name. Called only by the triggers
-- below, and only while economy.name_claims is on.
CREATE OR REPLACE PROCEDURE name_claim_take(
    IN p_kind VARCHAR(10) CHARACTER SET ascii COLLATE ascii_bin,
    IN p_ref  VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    IN p_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
proc: BEGIN
    DECLARE v_enforcing INT DEFAULT 0;
    -- The holder on the claim row.
    DECLARE v_kind VARCHAR(10) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
    DECLARE v_ref  VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
    -- The other holder of the name, when there is one.
    DECLARE v_other_kind VARCHAR(10) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
    DECLARE v_other_ref  VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
    DECLARE v_in_use INT DEFAULT 0;
    DECLARE v_message VARCHAR(128);

    IF p_name IS NULL OR p_name = '' THEN LEAVE proc; END IF;

    -- Insert the claim, or lock the row somebody else inserted. Two writers that
    -- want one name wait for each other here. ON DUPLICATE KEY UPDATE takes an
    -- exclusive lock on the existing row. A plain INSERT would take a shared one,
    -- and two of those deadlock when each then asks for the exclusive lock.
    INSERT INTO name_claims (name_key, holder_kind, holder_ref) VALUES (p_name, p_kind, p_ref)
        ON DUPLICATE KEY UPDATE name_key = name_key;
    -- A locking read returns the latest committed row, whatever this
    -- transaction's snapshot shows.
    SELECT holder_kind, holder_ref INTO v_kind, v_ref FROM name_claims WHERE name_key = p_name FOR UPDATE;
    IF v_kind IS NULL THEN LEAVE proc; END IF;

    -- A recorded holder that no longer uses the name loses the claim. That
    -- happens when it was renamed while recording was off. Read its row by
    -- primary key with a lock, so the answer is the latest committed one: a
    -- snapshot older than the holder's commit would call a live claim stale.
    IF NOT (v_kind = p_kind AND v_ref = p_ref) THEN
        IF v_kind = 'PLAYER' THEN
            SELECT COUNT(*) INTO v_in_use FROM economy_players FORCE INDEX (PRIMARY)
             WHERE player_uuid_bin = UNHEX(v_ref) AND current_name = p_name
               AND current_name <> HEX(player_uuid_bin)
              LOCK IN SHARE MODE;
        ELSEIF v_kind = 'FIRM' THEN
            SELECT COUNT(*) INTO v_in_use FROM firm FORCE INDEX (PRIMARY)
             WHERE firm_id = CAST(v_ref AS UNSIGNED) AND reserved_display_name = p_name
              LOCK IN SHARE MODE;
        ELSE
            SELECT COUNT(*) INTO v_in_use FROM accounts FORCE INDEX (PRIMARY)
             WHERE account_id = CAST(v_ref AS UNSIGNED) AND account_type = 'GOVERNMENT'
               AND display_name = p_name
              LOCK IN SHARE MODE;
        END IF;
        IF v_in_use = 0 THEN
            UPDATE name_claims SET holder_kind = p_kind, holder_ref = p_ref, claimed_at = CURRENT_TIMESTAMP
             WHERE name_key = p_name;
            SET v_kind = p_kind, v_ref = p_ref;
        END IF;
    END IF;

    IF v_kind = p_kind AND v_ref = p_ref THEN
        -- The claim is ours. Look for a holder written before recording started:
        -- a player, then a government account, then a firm. These reads take no
        -- locks. Two firms cannot share a reserved name (uq_firm_reserved_display_name)
        -- and two players cannot share a name (uq_economy_players_name).
        IF p_kind <> 'PLAYER' THEN
            SELECT 'PLAYER', MAX(HEX(player_uuid_bin)) INTO v_other_kind, v_other_ref FROM economy_players
             WHERE name_lower = p_name AND current_name <> HEX(player_uuid_bin);
        END IF;
        IF v_other_ref IS NULL THEN
            SELECT 'GOVERNMENT', MAX(account_id) INTO v_other_kind, v_other_ref FROM accounts
             WHERE account_type = 'GOVERNMENT' AND display_name = p_name
               AND NOT (p_kind = 'GOVERNMENT' AND account_id = CAST(p_ref AS UNSIGNED));
        END IF;
        IF v_other_ref IS NULL AND p_kind <> 'FIRM' THEN
            SELECT 'FIRM', MAX(firm_id) INTO v_other_kind, v_other_ref FROM firm
             WHERE reserved_display_name = p_name;
        END IF;
        IF v_other_ref IS NULL THEN LEAVE proc; END IF;
    ELSE
        SET v_other_kind = v_kind, v_other_ref = v_ref;
    END IF;

    -- Two holders want p_name: (p_kind, p_ref) and (v_other_kind, v_other_ref).
    IF p_kind = 'PLAYER' THEN
        IF v_other_kind = 'FIRM' THEN
            UPDATE name_claims SET holder_kind = p_kind, holder_ref = p_ref, claimed_at = CURRENT_TIMESTAMP
             WHERE name_key = p_name AND NOT (holder_kind = p_kind AND holder_ref = p_ref);
            INSERT INTO name_claim_events (name_key, outcome, claimant_kind, claimant_ref, holder_kind, holder_ref)
            VALUES (p_name, 'DISPLACED', p_kind, p_ref, v_other_kind, v_other_ref);
        ELSE
            UPDATE name_claims SET holder_kind = v_other_kind, holder_ref = v_other_ref
             WHERE name_key = p_name AND holder_kind = p_kind AND holder_ref = p_ref;
            INSERT INTO name_claim_events (name_key, outcome, claimant_kind, claimant_ref, holder_kind, holder_ref)
            VALUES (p_name, 'KEPT', p_kind, p_ref, v_other_kind, v_other_ref);
        END IF;
        LEAVE proc;
    END IF;

    SELECT COALESCE(MAX(enabled), 0) INTO v_enforcing FROM feature_flags WHERE name = 'economy.name_namespace';
    IF v_enforcing = 1 THEN
        -- The caller's statement fails and rolls back, this procedure's writes
        -- with it. NameReservationErrors and the REST API key on the prefix.
        SET v_message = CONCAT('GLOBAL_NAME_CONFLICT: name held by ', v_other_kind, ' ', v_other_ref);
        SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO = 1644, MESSAGE_TEXT = v_message;
    END IF;

    -- Recording only: the earlier holder keeps the claim and the write goes through.
    UPDATE name_claims SET holder_kind = v_other_kind, holder_ref = v_other_ref
     WHERE name_key = p_name AND holder_kind = p_kind AND holder_ref = p_ref;
    INSERT INTO name_claim_events (name_key, outcome, claimant_kind, claimant_ref, holder_kind, holder_ref)
    VALUES (p_name, 'WOULD_REFUSE', p_kind, p_ref, v_other_kind, v_other_ref);
END$$

-- The holder (p_kind, p_ref) no longer uses p_name. Called only by the triggers
-- below, and only while economy.name_claims is on.
CREATE OR REPLACE PROCEDURE name_claim_drop(
    IN p_kind VARCHAR(10) CHARACTER SET ascii COLLATE ascii_bin,
    IN p_ref  VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin,
    IN p_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
proc: BEGIN
    DECLARE v_mine INT DEFAULT 0;

    IF p_name IS NULL OR p_name = '' THEN LEAVE proc; END IF;

    -- Look first. A DELETE that matches no row locks the gap where the name
    -- sorts until the caller commits, and in a nearly empty table that gap is
    -- most of the index. A claim this misses is found unused by the next writer
    -- that wants the name.
    SELECT COUNT(*) INTO v_mine FROM name_claims
     WHERE name_key = p_name AND holder_kind = p_kind AND holder_ref = p_ref;
    IF v_mine > 0 THEN
        DELETE FROM name_claims WHERE name_key = p_name AND holder_kind = p_kind AND holder_ref = p_ref;
    END IF;
END$$

-- Each trigger works out from the row alone which name it held before and holds
-- now. A login that only moves last_seen, a change of owner, an archived flag or
-- a personal wallet changes neither, and the trigger ends there without reading
-- anything. When the name did change, the trigger reads economy.name_claims and
-- calls a procedure only if it is on. An ordinary payment writes only to the
-- ledger tables, so it does not reach these triggers at all.
-- AFTER, not BEFORE: see V65 for what MariaDB 11.4.5 does with BEFORE INSERT.

CREATE OR REPLACE TRIGGER name_claims_players_ai AFTER INSERT ON economy_players FOR EACH ROW
BEGIN
    DECLARE v_new VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN NEW.current_name <> '' AND NEW.current_name <> HEX(NEW.player_uuid_bin) THEN NEW.current_name END;
    IF v_new IS NOT NULL THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            CALL name_claim_take('PLAYER', HEX(NEW.player_uuid_bin), v_new);
        END IF;
    END IF;
END$$

CREATE OR REPLACE TRIGGER name_claims_players_au AFTER UPDATE ON economy_players FOR EACH ROW
BEGIN
    DECLARE v_old VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN OLD.current_name <> '' AND OLD.current_name <> HEX(OLD.player_uuid_bin) THEN OLD.current_name END;
    DECLARE v_new VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN NEW.current_name <> '' AND NEW.current_name <> HEX(NEW.player_uuid_bin) THEN NEW.current_name END;
    IF NOT (v_new <=> v_old AND NEW.player_uuid_bin = OLD.player_uuid_bin) THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            IF v_old IS NOT NULL THEN CALL name_claim_drop('PLAYER', HEX(OLD.player_uuid_bin), v_old); END IF;
            IF v_new IS NOT NULL THEN CALL name_claim_take('PLAYER', HEX(NEW.player_uuid_bin), v_new); END IF;
        END IF;
    END IF;
END$$

CREATE OR REPLACE TRIGGER name_claims_players_ad AFTER DELETE ON economy_players FOR EACH ROW
BEGIN
    DECLARE v_old VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN OLD.current_name <> '' AND OLD.current_name <> HEX(OLD.player_uuid_bin) THEN OLD.current_name END;
    IF v_old IS NOT NULL THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            CALL name_claim_drop('PLAYER', HEX(OLD.player_uuid_bin), v_old);
        END IF;
    END IF;
END$$

-- A firm's reserved name, as firm.reserved_display_name computes it.
CREATE OR REPLACE TRIGGER name_claims_firm_ai AFTER INSERT ON firm FOR EACH ROW
BEGIN
    DECLARE v_new VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN NEW.is_archived = 1 AND NEW.name_released = 1 THEN NULL ELSE NULLIF(NEW.display_name, '') END;
    IF v_new IS NOT NULL THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            CALL name_claim_take('FIRM', NEW.firm_id, v_new);
        END IF;
    END IF;
END$$

CREATE OR REPLACE TRIGGER name_claims_firm_au AFTER UPDATE ON firm FOR EACH ROW
BEGIN
    DECLARE v_old VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN OLD.is_archived = 1 AND OLD.name_released = 1 THEN NULL ELSE NULLIF(OLD.display_name, '') END;
    DECLARE v_new VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN NEW.is_archived = 1 AND NEW.name_released = 1 THEN NULL ELSE NULLIF(NEW.display_name, '') END;
    IF NOT (v_new <=> v_old AND NEW.firm_id = OLD.firm_id) THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            IF v_old IS NOT NULL THEN CALL name_claim_drop('FIRM', OLD.firm_id, v_old); END IF;
            IF v_new IS NOT NULL THEN CALL name_claim_take('FIRM', NEW.firm_id, v_new); END IF;
        END IF;
    END IF;
END$$

CREATE OR REPLACE TRIGGER name_claims_firm_ad AFTER DELETE ON firm FOR EACH ROW
BEGIN
    DECLARE v_old VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN OLD.is_archived = 1 AND OLD.name_released = 1 THEN NULL ELSE NULLIF(OLD.display_name, '') END;
    IF v_old IS NOT NULL THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            CALL name_claim_drop('FIRM', OLD.firm_id, v_old);
        END IF;
    END IF;
END$$

-- Only GOVERNMENT accounts hold a name. Every other account type yields NULL
-- here, so a wallet or business account write ends at the first IF.
CREATE OR REPLACE TRIGGER name_claims_accounts_ai AFTER INSERT ON accounts FOR EACH ROW
BEGIN
    DECLARE v_new VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN NEW.account_type = 'GOVERNMENT' THEN NULLIF(NEW.display_name, '') END;
    IF v_new IS NOT NULL THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            CALL name_claim_take('GOVERNMENT', NEW.account_id, v_new);
        END IF;
    END IF;
END$$

CREATE OR REPLACE TRIGGER name_claims_accounts_au AFTER UPDATE ON accounts FOR EACH ROW
BEGIN
    DECLARE v_old VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN OLD.account_type = 'GOVERNMENT' THEN NULLIF(OLD.display_name, '') END;
    DECLARE v_new VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN NEW.account_type = 'GOVERNMENT' THEN NULLIF(NEW.display_name, '') END;
    IF NOT (v_new <=> v_old AND NEW.account_id = OLD.account_id) THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            IF v_old IS NOT NULL THEN CALL name_claim_drop('GOVERNMENT', OLD.account_id, v_old); END IF;
            IF v_new IS NOT NULL THEN CALL name_claim_take('GOVERNMENT', NEW.account_id, v_new); END IF;
        END IF;
    END IF;
END$$

CREATE OR REPLACE TRIGGER name_claims_accounts_ad AFTER DELETE ON accounts FOR EACH ROW
BEGIN
    DECLARE v_old VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT
        CASE WHEN OLD.account_type = 'GOVERNMENT' THEN NULLIF(OLD.display_name, '') END;
    IF v_old IS NOT NULL THEN
        IF (SELECT COALESCE(MAX(enabled), 0) FROM feature_flags WHERE name = 'economy.name_claims') = 1 THEN
            CALL name_claim_drop('GOVERNMENT', OLD.account_id, v_old);
        END IF;
    END IF;
END$$

DELIMITER ;
