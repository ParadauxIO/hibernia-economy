package io.paradaux.business.mappers;

import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Reads the firm year-end recap in {@code business_wrapped} and records who has opened it
 * (PAR-657). The operator script writes the recap rows; the plugin reads them and writes only
 * {@code business_wrapped_opened}.
 *
 * <p>Every read is restricted to the newest edition in the table, to firms that are not archived,
 * and to the player's own firms: the proprietor, or a current employee. A firm the player is not
 * part of never matches, so a caller cannot tell it from a firm with no recap.
 */
@Mapper
public interface WrappedMapper {

    String SELECT = """
            SELECT w.firm_id AS firmId,
                   f.display_name AS firmName,
                   w.edition AS edition,
                   w.recap AS recap,
                   o.opened_at IS NOT NULL AS opened,
                   w.built_at >= CURRENT_TIMESTAMP(3) - INTERVAL #{recentDays} DAY AS recent
              FROM business_wrapped w
              JOIN firm f ON f.firm_id = w.firm_id AND f.is_archived = 0
              LEFT JOIN business_wrapped_opened o
                     ON o.firm_id = w.firm_id
                    AND o.edition = w.edition
                    AND o.player_uuid_bin = uuid_to_bin(#{playerUuid})
             WHERE w.edition = (SELECT MAX(edition) FROM business_wrapped)
               AND (f.proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
                    OR EXISTS (SELECT 1
                                 FROM firm_employee e
                                WHERE e.firm_id = f.firm_id
                                  AND e.player_uuid_bin = uuid_to_bin(#{playerUuid})
                                  AND e.is_current = 1))
            """;

    /**
     * The player's recap for one firm in the current edition, or {@code null} when the firm has
     * none or the player is not its proprietor or a current employee.
     *
     * @param recentDays how many days back from now a row's {@code built_at} counts as recent
     */
    @Select(SELECT + " AND w.firm_id = #{firmId}")
    WrappedRow find(
            @Param("playerUuid") String playerUuid, @Param("firmId") int firmId, @Param("recentDays") int recentDays);

    /** Every current-edition recap the player can open, by firm name. */
    @Select(SELECT + " ORDER BY f.display_name, w.firm_id")
    List<WrappedRow> listOpenable(@Param("playerUuid") String playerUuid, @Param("recentDays") int recentDays);

    /** The recaps the player has not opened and that were built within {@code recentDays}. */
    @Select(SELECT + " AND o.opened_at IS NULL AND w.built_at >= CURRENT_TIMESTAMP(3) - INTERVAL #{recentDays} DAY"
            + " ORDER BY f.display_name, w.firm_id")
    List<WrappedRow> listPending(@Param("playerUuid") String playerUuid, @Param("recentDays") int recentDays);

    /** Records that the player opened the firm's recap, unless it is already recorded. */
    @Insert("""
            INSERT IGNORE INTO business_wrapped_opened (firm_id, edition, player_uuid_bin)
            VALUES (#{firmId}, #{edition}, uuid_to_bin(#{playerUuid}))
            """)
    int markOpened(@Param("playerUuid") String playerUuid, @Param("firmId") int firmId, @Param("edition") int edition);
}
