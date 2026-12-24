package io.paradaux.business.mappers;

import io.paradaux.business.internal.model.FirmEmployee;
import java.util.List;
import org.apache.ibatis.annotations.*;

public interface FirmStaffMapper {

    /** Same grants as the staff permission check, batched across all active firms for Tab. */
    @Select("""
            <script>
            SELECT f.display_name FROM firm f WHERE f.is_archived = 0 AND
               (f.proprietor_uuid_bin = uuid_to_bin(#{actor}) OR EXISTS (
                 SELECT 1 FROM firm_employee e JOIN firm_role r ON r.role_id = e.role_id
                   JOIN firm_active_permission rp ON rp.role_id = r.role_id
                  WHERE e.firm_id = f.firm_id AND r.firm_id = f.firm_id AND e.player_uuid_bin = uuid_to_bin(#{actor})
                    AND e.is_current = 1 AND r.deleted_at IS NULL AND rp.permission IN
                    <foreach collection="grants" item="grant" open="(" separator="," close=")">#{grant}</foreach>))
            ORDER BY f.display_name
            </script>
            """)
    List<String> permittedFirms(@Param("actor") String actor, @Param("grants") List<String> grants);

    // Match findRoleAbove / findRoleBelow. The lowest rank_order belongs to the proprietor.
    @Select("""
            SELECT DISTINCT p.current_name
            FROM firm_employee e JOIN firm f ON f.firm_id = e.firm_id
            JOIN firm_role r ON r.role_id = e.role_id
            JOIN economy_players p ON p.player_uuid_bin = e.player_uuid_bin
            WHERE e.firm_id = #{firmId} AND e.is_current = 1 AND r.deleted_at IS NULL
              AND e.player_uuid_bin <> uuid_to_bin(#{actor}) AND f.is_archived = 0
              AND (#{action} = 'INSPECT' OR (#{action} IN ('FIRE','ASSIGN') AND e.player_uuid_bin <> f.proprietor_uuid_bin)
                OR EXISTS (SELECT 1 FROM firm_role dest WHERE dest.firm_id = e.firm_id AND dest.deleted_at IS NULL
                    AND ((#{action} = 'DEMOTE' AND dest.rank_order > r.rank_order)
                      OR (#{action} = 'PROMOTE' AND dest.rank_order < r.rank_order
                        AND dest.rank_order > (SELECT MIN(rank_order) FROM firm_role
                                               WHERE firm_id = e.firm_id AND deleted_at IS NULL)))))
            ORDER BY p.current_name
            """)
    List<String> actionCandidates(
            @Param("firmId") int firmId, @Param("actor") String actor, @Param("action") String action);

    @Select("""
            SELECT r.name
            FROM firm_employee e
            JOIN firm_role r ON e.role_id = r.role_id AND r.firm_id=e.firm_id AND r.deleted_at IS NULL
            WHERE e.firm_id = #{firmId}
              AND e.player_uuid_bin = uuid_to_bin(#{playerUuid})
              AND e.is_current = 1
            """)
    String getCurrentRole(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    @Update("""
            UPDATE firm_employee e
            JOIN firm_role r
              ON r.firm_id = e.firm_id
             AND r.name = #{newRole} AND r.deleted_at IS NULL
               SET e.role_id = r.role_id
             WHERE e.firm_id = #{firmId}
               AND e.player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND e.is_current = 1
            """)
    int updateCurrentRole(
            @Param("firmId") int firmId, @Param("playerUuid") String playerUuid, @Param("newRole") String newRole);

    @Select("""
            SELECT EXISTS(
                SELECT 1
                FROM firm_employee e
                WHERE e.firm_id = #{firmId}
                  AND e.player_uuid_bin = uuid_to_bin(#{playerUuid})
                  AND e.is_current = 1
            )
            """)
    boolean isEmployedBy(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    @Insert("""
            INSERT INTO firm_employee (firm_id, player_uuid_bin, role_id, joined_at, added_by_uuid_bin)
            SELECT #{firmId},
                   uuid_to_bin(#{playerUuid}),
                   r.role_id,
                   CURRENT_TIMESTAMP,
                   uuid_to_bin(#{actorUuid})
              FROM firm_role r
             WHERE r.firm_id = #{firmId}
               AND r.name = #{roleName} AND r.deleted_at IS NULL
            """)
    int insertEmployment(
            @Param("firmId") int firmId,
            @Param("playerUuid") String playerUuid,
            @Param("roleName") String roleName,
            @Param("actorUuid") String actorUuid);

    @Update("""
                UPDATE firm_employee
                   SET left_at = CURRENT_TIMESTAMP,
                       removed_by_uuid_bin = uuid_to_bin(#{actorUuid})
                 WHERE firm_id = #{firmId}
                   AND player_uuid_bin = uuid_to_bin(#{playerUuid})
                   AND left_at IS NULL
            """)
    int endCurrentEmployment(
            @Param("firmId") int firmId, @Param("playerUuid") String playerUuid, @Param("actorUuid") String actorUuid);

    @Select("""
            SELECT e.firm_id                                AS firmId,
                   bin_to_uuid(e.player_uuid_bin)           AS playerUuid,
                   r.name                                   AS roleName,
                   e.joined_at                              AS joinedAt,
                   e.left_at                                AS leftAt,
                   bin_to_uuid(e.added_by_uuid_bin)         AS addedBy,
                   bin_to_uuid(e.removed_by_uuid_bin)       AS removedBy,
                   e.is_current                             AS current
              FROM firm_employee e
              JOIN firm_role r ON e.role_id = r.role_id AND r.firm_id=e.firm_id AND r.deleted_at IS NULL
             WHERE e.firm_id = #{firmId}
               AND e.is_current = 1
             ORDER BY e.joined_at ASC
            """)
    List<FirmEmployee> listCurrentEmployeesByFirm(@Param("firmId") int firmId);

    /** {@link #listCurrentEmployeesByFirm} for many firms in one round trip (PAR-609). */
    @Select("""
            <script>
            SELECT e.firm_id                                AS firmId,
                   bin_to_uuid(e.player_uuid_bin)           AS playerUuid,
                   r.name                                   AS roleName,
                   e.joined_at                              AS joinedAt,
                   e.left_at                                AS leftAt,
                   bin_to_uuid(e.added_by_uuid_bin)         AS addedBy,
                   bin_to_uuid(e.removed_by_uuid_bin)       AS removedBy,
                   e.is_current                             AS current
              FROM firm_employee e
              JOIN firm_role r ON e.role_id = r.role_id AND r.firm_id=e.firm_id AND r.deleted_at IS NULL
             WHERE e.firm_id IN
             <foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach>
               AND e.is_current = 1
             ORDER BY e.firm_id, e.joined_at ASC
            </script>
            """)
    List<FirmEmployee> listCurrentEmployeesByFirms(@Param("ids") List<Integer> ids);
}
