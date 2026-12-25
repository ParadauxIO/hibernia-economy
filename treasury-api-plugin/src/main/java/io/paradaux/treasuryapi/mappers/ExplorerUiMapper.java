package io.paradaux.treasuryapi.mappers;

import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Writes the explorer auth tables from in-game commands: role grants, the
 * identity link, and link-code redemption. UUID params use the registered
 * {@code UuidBinaryTypeHandler}.
 */
@Mapper
public interface ExplorerUiMapper {

    @Select("SELECT EXISTS(SELECT 1 FROM explorer_role_definition WHERE role_key = #{role})")
    boolean roleExists(@Param("role") String role);

    @Select("SELECT EXISTS(SELECT 1 FROM explorer_role WHERE player_uuid_bin = #{uuid} AND role = #{role})")
    boolean hasRole(@Param("uuid") UUID uuid, @Param("role") String role);

    @Insert("INSERT INTO explorer_role (player_uuid_bin, role, granted_by_uuid_bin) "
            + "VALUES (#{uuid}, #{role}, #{grantedBy}) ON DUPLICATE KEY UPDATE role = VALUES(role), "
            + "granted_by_uuid_bin = VALUES(granted_by_uuid_bin), granted_at = CURRENT_TIMESTAMP")
    void addRole(@Param("uuid") UUID uuid, @Param("role") String role, @Param("grantedBy") UUID grantedBy);

    /**
     * Appends an in-game role change to the explorer audit trail. {@code actorSub} is the
     * acting player's UUID text, or {@code CONSOLE}; {@code action} is {@code role.assign}
     * or {@code role.unassign}; the target is the player whose roles changed.
     */
    @Insert("INSERT INTO explorer_audit (actor_sub, actor_uuid_bin, actor_role, action, method, path, "
            + "target_type, target_id, outcome, after_json) "
            + "VALUES (#{actorSub}, #{actorUuid}, NULL, #{action}, 'CMD', '/treasuryapi/ui/user', "
            + "'player', #{targetId}, 200, JSON_OBJECT('role', #{role}))")
    void insertRoleAudit(
            @Param("actorSub") String actorSub,
            @Param("actorUuid") UUID actorUuid,
            @Param("action") String action,
            @Param("targetId") String targetId,
            @Param("role") String role);

    @Delete("DELETE FROM explorer_role WHERE player_uuid_bin = #{uuid} AND role = #{role}")
    int removeRole(@Param("uuid") UUID uuid, @Param("role") String role);

    @Select("SELECT role FROM explorer_role WHERE player_uuid_bin = #{uuid} ORDER BY role")
    List<String> listRoles(@Param("uuid") UUID uuid);

    /** Up to two matches: recovery must reject ambiguous identity links. */
    @Select("SELECT keycloak_sub FROM explorer_identity WHERE player_uuid_bin = #{uuid} LIMIT 2")
    List<String> findLinkedSubjects(@Param("uuid") UUID uuid);

    /** A pending request can be approved once, while still unexpired. */
    @Update("UPDATE explorer_password_recovery SET keycloak_sub = #{sub}, player_uuid_bin = #{uuid} "
            + "WHERE code_hash = #{hash} AND expires_at > NOW() AND keycloak_sub IS NULL")
    int approveRecovery(@Param("hash") String hash, @Param("sub") String sub, @Param("uuid") UUID uuid);

    /** Returns the keycloak_sub for a valid (unexpired) code, or null. */
    @Select("SELECT keycloak_sub FROM explorer_link_code WHERE code = #{code} AND expires_at > NOW()")
    String findValidLinkSub(@Param("code") String code);

    /** The player name a valid code was issued for, or null when none was recorded. */
    @Select("SELECT minecraft_name FROM explorer_link_code WHERE code = #{code} AND expires_at > NOW()")
    String findValidLinkMinecraftName(@Param("code") String code);

    /** The web login's username stored on a valid code, or null when none was recorded. */
    @Select("SELECT web_username FROM explorer_link_code WHERE code = #{code} AND expires_at > NOW()")
    String findValidLinkWebUsername(@Param("code") String code);

    /**
     * Atomically claims (redeems) a link code: deletes it only if it still exists
     * and is unexpired, in a single statement. Returns the affected-row count — 1
     * means THIS caller won the single-use claim, 0 means the code was already
     * redeemed, expired, or never existed. This is the authoritative single-use
     * guard: two concurrent {@code /treasuryapi ui link} redemptions race on this
     * DELETE, and only the one that gets the row (count 1) proceeds.
     */
    @Delete("DELETE FROM explorer_link_code WHERE code = #{code} AND expires_at > NOW()")
    int claimLinkCode(@Param("code") String code);

    @Insert("INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin, minecraft_name, linked_by) "
            + "SELECT #{sub}, #{uuid}, #{name}, #{linkedBy} FROM DUAL "
            + "WHERE NOT EXISTS (SELECT 1 FROM explorer_identity_review "
            + "WHERE keycloak_sub = #{sub} OR player_uuid_bin = #{uuid})")
    int insertIdentity(
            @Param("sub") String sub,
            @Param("uuid") UUID uuid,
            @Param("name") String name,
            @Param("linkedBy") String linkedBy);
}
