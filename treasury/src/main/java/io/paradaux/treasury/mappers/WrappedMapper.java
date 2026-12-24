package io.paradaux.treasury.mappers;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Reads and marks the year-end recap in {@code treasury_wrapped} (PAR-654). The operator script
 * writes the rows; Treasury reads one by primary key and sets {@code opened_at} once.
 */
@Mapper
public interface WrappedMapper {

    /**
     * The player's row for the current edition, the newest year in the table, or {@code null}.
     * A player with a row only for an older edition gets {@code null}.
     *
     * @param recentDays how many days back from now a row's {@code built_at} counts as recent
     */
    @Select("""
            SELECT edition, recap,
                   opened_at IS NOT NULL AS opened,
                   built_at >= CURRENT_TIMESTAMP(3) - INTERVAL #{recentDays} DAY AS recent
              FROM treasury_wrapped
             WHERE player_uuid_bin = #{playerUuid}
               AND edition = (SELECT MAX(edition) FROM treasury_wrapped)
            """)
    WrappedRow findCurrent(@Param("playerUuid") UUID playerUuid, @Param("recentDays") int recentDays);

    /** Sets {@code opened_at} unless it is already set. Returns 1 when it was set by this call. */
    @Update("""
            UPDATE treasury_wrapped
               SET opened_at = CURRENT_TIMESTAMP(3)
             WHERE player_uuid_bin = #{playerUuid}
               AND edition = #{edition}
               AND opened_at IS NULL
            """)
    int markOpened(@Param("playerUuid") UUID playerUuid, @Param("edition") int edition);
}
