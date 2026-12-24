package io.paradaux.treasuryrestapi.mapper;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Admin changes to the name a player holds in {@code economy_players}. A player with no
 * name is stored with {@code HEX(player_uuid_bin)} as {@code current_name}; the rest of
 * the economy already reads that as "no name".
 */
@Mapper
public interface PlayerNameMapper {

    /**
     * Locks the player's row and returns the name they hold. Returns {@code null} when
     * there is no row or the player already has no name (the placeholder).
     */
    @Select("SELECT CASE WHEN current_name = HEX(player_uuid_bin) THEN NULL ELSE current_name END "
            + "FROM economy_players WHERE player_uuid_bin = #{playerUuid} FOR UPDATE")
    String findNameForUpdate(@Param("playerUuid") UUID playerUuid);

    /**
     * Gives the player no name, but only while they still hold {@code expectedName} and
     * that name is also the display name of the government account {@code accountId}.
     * The database's own collation decides whether two names are the same name.
     * {@code last_seen} is assigned to itself because the column is
     * {@code ON UPDATE CURRENT_TIMESTAMP}, and retiring a name is not activity.
     *
     * @return rows changed: 1, or 0 when a condition no longer holds
     */
    @Update("UPDATE economy_players p JOIN accounts a ON a.account_id = #{accountId} "
            + "SET p.current_name = HEX(p.player_uuid_bin), p.last_seen = p.last_seen "
            + "WHERE p.player_uuid_bin = #{playerUuid} AND p.current_name = #{expectedName} "
            + "AND a.account_type = 'GOVERNMENT' AND a.display_name = p.current_name")
    int retireIfSharedWithGovernment(
            @Param("playerUuid") UUID playerUuid,
            @Param("accountId") long accountId,
            @Param("expectedName") String expectedName);
}
