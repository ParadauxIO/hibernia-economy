package io.paradaux.treasuryrestapi.mapper;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Reads the Explorer's role tables, which all predate V79. */
@Mapper
public interface DeveloperAppGateMapper {

    /**
     * Mirrors {@code resolveAuthorization} in economy-explorer/lib/sql/role.ts: the implicit
     * {@code player} baseline, direct roles, and roles held through a group whose membership
     * is active ({@code lib/sql/group-membership.ts}).
     */
    @Select("""
            SELECT EXISTS (
              SELECT 1 FROM explorer_role_permission p
              WHERE p.permission = #{permission} AND (
                p.role_key = 'player'
                OR EXISTS (SELECT 1 FROM explorer_role r
                            WHERE r.role = p.role_key AND r.player_uuid_bin = #{player})
                OR EXISTS (SELECT 1 FROM explorer_group_capability gc
                  JOIN explorer_group_member gm ON gm.group_id = gc.group_id
                  JOIN explorer_group g ON g.group_id = gm.group_id
                  WHERE gc.capability = p.role_key AND gm.player_uuid_bin = #{player}
                    AND (gm.source = 'manual' OR (
                      gm.synced_at > CURRENT_TIMESTAMP - INTERVAL 1 HOUR AND (
                        (gm.source = 'luckperms' AND EXISTS (
                          SELECT 1 FROM explorer_group lg
                           WHERE lg.group_id = gm.group_id AND lg.luckperms_node IS NOT NULL))
                        OR (gm.source IN ('business', 'realty') AND EXISTS (
                          SELECT 1 FROM explorer_group_sync s
                           WHERE s.group_id = gm.group_id AND s.source = gm.source
                             AND BINARY s.selector = BINARY gm.sync_selector))))))))
            """)
    boolean holdsPermission(@Param("player") UUID player, @Param("permission") String permission);
}
