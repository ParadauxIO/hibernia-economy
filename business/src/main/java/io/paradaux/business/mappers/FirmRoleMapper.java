package io.paradaux.business.mappers;

import io.paradaux.business.internal.model.FirmRole;
import io.paradaux.business.internal.model.FirmRolePermission;
import io.paradaux.business.model.RolePermission;
import java.util.List;
import org.apache.ibatis.annotations.*;

/**
 * Roles and per-role permissions on a firm.
 *
 * <p><b>Soft-delete semantics.</b> Deleting a role or revoking a permission
 * sets {@code deleted_at} instead of removing the row. All reads filter on
 * {@code deleted_at IS NULL}. Re-creating a role with the same name (after
 * deletion) goes through {@link #reviveRole} to clear {@code deleted_at} and
 * reuse the existing {@code role_id} so historical permissions and employee
 * assignments tied to that id remain consistent.
 *
 * <p>Both unique keys ({@code (firm_id, name)} and {@code (firm_id, rank_order)})
 * span soft-deleted rows, so a deleted role keeps its rank until
 * {@link #releaseDeletedRank} moves it out of the way.
 */
public interface FirmRoleMapper {
    @Select("SELECT active FROM firm_permission_mode")
    boolean granularEnabled();

    @Select("""
      SELECT active AND (EXISTS(SELECT 1 FROM feature_flags WHERE name='business.role_edits' AND enabled=1)
        OR EXISTS(SELECT 1 FROM firm_access_cutover WHERE version=2)) FROM firm_permission_mode
      """)
    boolean useGranularDefaults();

    @Insert("""
      INSERT INTO firm_node_grant(role_id,source,permission)
      SELECT role_id,'DIRECT',#{permission.node} FROM firm_role
      WHERE firm_id=#{firmId} AND name=#{roleName} AND deleted_at IS NULL
      """)
    int addNode(FirmRolePermission permission);

    @Select("""
      SELECT EXISTS(SELECT 1 FROM feature_flags WHERE name='business.permissions.shadow' AND enabled=1)
        AND NOT active FROM firm_permission_mode
      """)
    boolean shadowEnabled();

    @Select("SELECT COUNT(*) FROM firm_permission_drift")
    @Options(timeout = 5)
    long shadowDifferences();

    // Filter unknown actions before MyBatis converts names to enum values.
    final class PermissionQuery {
        private PermissionQuery() {}

        private static String actions() {
            return java.util.Arrays.stream(RolePermission.values())
                    .map(p -> "'" + p.getNode() + "'")
                    .collect(java.util.stream.Collectors.joining(","));
        }

        public static String select() {
            return """
                SELECT r.firm_id AS firmId, r.name AS roleName, UPPER(REPLACE(rp.permission, '.', '_')) AS permission
                FROM firm_active_permission rp JOIN firm_role r ON rp.role_id=r.role_id
                WHERE r.firm_id=#{firmId} AND r.name=#{roleName}
                  AND r.deleted_at IS NULL
                  AND rp.permission IN (%s)
                ORDER BY rp.permission
                """.formatted(actions());
        }

        /** Every live role's permissions for many firms (PAR-609). */
        public static String selectByFirms() {
            return """
                <script>
                SELECT r.firm_id AS firmId, r.name AS roleName, UPPER(REPLACE(rp.permission, '.', '_')) AS permission
                FROM firm_active_permission rp JOIN firm_role r ON rp.role_id=r.role_id
                WHERE r.firm_id IN
                <foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach>
                  AND r.deleted_at IS NULL
                  AND rp.permission IN (%s)
                ORDER BY r.firm_id, r.name, rp.permission
                </script>
                """.formatted(actions());
        }
    }

    @Update(
            "CALL change_firm_role(#{firm},uuid_to_bin(#{actor}),#{operation},#{name},#{newName},#{rank},#{actions},NULL)")
    void changeRole(
            @Param("firm") int firm,
            @Param("actor") String actor,
            @Param("operation") String operation,
            @Param("name") String name,
            @Param("newName") String newName,
            @Param("rank") Integer rank,
            @Param("actions") String actions);

    @Select("SELECT firm_id FROM firm WHERE firm_id=#{id} AND is_archived=0 FOR UPDATE")
    Integer lockAccess(int id);

    @Insert(
            "INSERT INTO firm_access_history(firm_id,actor,operation,details) VALUES(#{firm},uuid_to_bin(#{actor}),'ASSIGN',#{details})")
    void recordAssignment(@Param("firm") int firm, @Param("actor") String actor, @Param("details") String details);

    @Select(
            "SELECT EXISTS(SELECT 1 FROM firm_employee_actions WHERE (SELECT active FROM firm_permission_mode)=1 AND firm_id=#{firm} AND subject_uuid_bin=uuid_to_bin(#{actor}) AND permission=#{action.node})")
    boolean hasAction(@Param("firm") int firm, @Param("actor") String actor, @Param("action") RolePermission action);

    /**
     * Insert a new role. Deliberately a plain insert: an upsert here fires on
     * the rank key as well as the name key, so a rank clash would silently
     * touch some other role instead of failing.
     */
    @Insert("""
            INSERT INTO firm_role (firm_id, name, rank_order)
            VALUES (#{firmId}, #{roleName}, #{roleRankOrder})
            """)
    int insertRole(FirmRole role);

    /**
     * Revive a soft-deleted role of the same name at the given rank, keeping
     * its {@code role_id} so historical {@code firm_employee.role_id}
     * references stay valid. Returns 0 when there is no such deleted role.
     */
    @Update("""
            UPDATE firm_role
               SET rank_order = #{roleRankOrder},
                   deleted_at = NULL
             WHERE firm_id = #{firmId}
               AND name = #{roleName}
               AND deleted_at IS NOT NULL
            """)
    int reviveRole(FirmRole role);

    /**
     * Free a rank still held by a soft-deleted role by parking that role on
     * {@code -role_id}, which no live role can use and no other parked role shares.
     */
    @Update("""
            UPDATE firm_role
               SET rank_order = -role_id
             WHERE firm_id = #{firmId}
               AND rank_order = #{rankOrder}
               AND deleted_at IS NOT NULL
            """)
    int releaseDeletedRank(@Param("firmId") int firmId, @Param("rankOrder") int rankOrder);

    /** Soft-delete a role by composite firmId + roleName. */
    @Update("""
            UPDATE firm_role
               SET deleted_at = CURRENT_TIMESTAMP
             WHERE firm_id = #{firmId}
               AND name = #{roleName}
               AND deleted_at IS NULL
            """)
    int deleteRole(@Param("firmId") int firmId, @Param("roleName") String roleName);

    /** Update only the rank order. */
    @Update("""
            UPDATE firm_role
               SET rank_order = #{newRank}
             WHERE firm_id = #{firmId}
               AND name = #{roleName}
               AND deleted_at IS NULL
            """)
    int updateRoleRank(@Param("firmId") int firmId, @Param("roleName") String roleName, @Param("newRank") int newRank);

    /** Rename a role. */
    @Update("""
            UPDATE firm_role
               SET name = #{newName}
             WHERE firm_id = #{firmId}
               AND name = #{oldName}
               AND deleted_at IS NULL
            """)
    int renameRole(@Param("firmId") int firmId, @Param("oldName") String oldName, @Param("newName") String newName);

    /** Find the proprietor role name (lowest rank_order). */
    @Select("""
            SELECT name
              FROM firm_role
             WHERE firm_id = #{firmId}
               AND deleted_at IS NULL
             ORDER BY rank_order ASC
             LIMIT 1
            """)
    String findProprietorRoleName(@Param("firmId") int firmId);

    /** Find the minimum rank_order for a firm. */
    @Select("""
            SELECT MIN(rank_order)
              FROM firm_role
             WHERE firm_id = #{firmId}
               AND deleted_at IS NULL
            """)
    Integer findMinRankOrder(@Param("firmId") int firmId);

    /** List roles for a firm, ordered by rank. */
    @Select("""
            SELECT firm_id    AS firmId,
                   name       AS roleName,
                   rank_order AS roleRankOrder
              FROM firm_role
             WHERE firm_id = #{firmId}
               AND deleted_at IS NULL
             ORDER BY rank_order ASC, name ASC
            """)
    List<FirmRole> listRolesByFirm(@Param("firmId") int firmId);

    /**
     * Add a permission to a role (uses role_id behind the scenes). Reactivates
     * a soft-deleted permission row of the same (role_id, permission) pair.
     */
    @Insert("""
            INSERT INTO firm_role_permission (role_id, permission)
            SELECT r.role_id, #{permission.node}
              FROM firm_role r
             WHERE r.firm_id = #{firmId}
               AND r.name = #{roleName}
               AND r.deleted_at IS NULL
            ON DUPLICATE KEY UPDATE deleted_at = NULL
            """)
    int addRolePermission(FirmRolePermission frp);

    /** Soft-remove a single permission from a role. */
    @Update("""
            UPDATE firm_role_permission rp
              JOIN firm_role r ON rp.role_id = r.role_id
               SET rp.deleted_at = CURRENT_TIMESTAMP
             WHERE r.firm_id = #{firmId}
               AND r.name = #{roleName}
               AND r.deleted_at IS NULL
               AND rp.permission = #{permission.node}
               AND rp.deleted_at IS NULL
            """)
    int deleteRolePermission(
            @Param("firmId") int firmId,
            @Param("roleName") String roleName,
            @Param("permission") RolePermission permission);

    /** List all permissions for a role. */
    @SelectProvider(type = PermissionQuery.class, method = "select")
    List<FirmRolePermission> listPermissionsByRole(@Param("firmId") int firmId, @Param("roleName") String roleName);

    @Select("""
        SELECT rank_order
        FROM firm_role
        WHERE firm_id = #{firmId}
          AND name = #{roleName}
          AND deleted_at IS NULL
        """)
    Integer getRank(@Param("firmId") int firmId, @Param("roleName") String roleName);

    /** Find the next role above, excluding the proprietor role (minimum rank_order). */
    @Select("""
        SELECT name
        FROM firm_role
        WHERE firm_id = #{firmId}
          AND deleted_at IS NULL
          AND rank_order < #{currentRank}
          AND rank_order > (SELECT MIN(rank_order) FROM firm_role
                             WHERE firm_id = #{firmId} AND deleted_at IS NULL)
        ORDER BY rank_order DESC
        LIMIT 1
        """)
    String findRoleAbove(@Param("firmId") int firmId, @Param("currentRank") int currentRank);

    @Select("""
        SELECT name
        FROM firm_role
        WHERE firm_id = #{firmId}
          AND deleted_at IS NULL
          AND rank_order > #{currentRank}
        ORDER BY rank_order ASC
        LIMIT 1
        """)
    String findRoleBelow(@Param("firmId") int firmId, @Param("currentRank") int currentRank);

    @Select("""
        SELECT 1
        FROM firm_role
        WHERE firm_id = #{firmId}
          AND name = #{roleName}
          AND deleted_at IS NULL
        """)
    Integer roleExists(@Param("firmId") int firmId, @Param("roleName") String roleName);

    @Select("""
        SELECT name
        FROM firm_role
        WHERE firm_id = #{firmId}
          AND deleted_at IS NULL
        ORDER BY rank_order DESC
        LIMIT 1
        """)
    String findLowestRole(@Param("firmId") int firmId);

    @Select("""
        SELECT firm_id    AS firmId,
               name       AS roleName,
               rank_order AS roleRankOrder
        FROM firm_role
        WHERE firm_id = #{firmId}
          AND deleted_at IS NULL
        ORDER BY rank_order ASC, name ASC
        """)
    List<FirmRole> getFirmRoles(@Param("firmId") int firmId);

    @SelectProvider(type = PermissionQuery.class, method = "select")
    List<FirmRolePermission> getFirmRolePermissions(@Param("firmId") int firmId, @Param("roleName") String roleName);

    /** {@link #getFirmRolePermissions} for every role of many firms in one round trip (PAR-609). */
    @SelectProvider(type = PermissionQuery.class, method = "selectByFirms")
    List<FirmRolePermission> listFirmRolePermissionsByFirms(@Param("ids") List<Integer> ids);
}
