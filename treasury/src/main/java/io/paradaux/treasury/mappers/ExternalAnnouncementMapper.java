package io.paradaux.treasury.mappers;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Reads and claims ledger transactions written by sources other than the in-game plugins, for
 * {@code ExternalAnnouncementService} (ADT-310). The watermark is the single row of
 * {@code external_announcement_cursor} (V74).
 */
@Mapper
public interface ExternalAnnouncementMapper {

    /** A positive posting to a personal account, with the name of the account that paid. */
    record Credit(UUID owner, BigDecimal amount, String sender) {}

    /** The watermark, or {@code null} while it has not been initialised. */
    @Select("SELECT last_txn_id FROM external_announcement_cursor WHERE id = 1")
    Long cursor();

    /**
     * Creates the watermark at the newest ledger transaction. A concurrent caller's identical insert is
     * ignored, so exactly one row results.
     */
    @Insert("INSERT IGNORE INTO external_announcement_cursor (id, last_txn_id) "
            + "SELECT 1, COALESCE(MAX(txn_id), 0) FROM ledger_txns")
    int initialiseCursor();

    /**
     * The newest transaction older than {@code settleSeconds}. A transaction that took an earlier id but has not
     * committed yet lands inside that window, so the watermark never passes it.
     */
    @Select("SELECT txn_id FROM ledger_txns WHERE trade_time <= NOW() - INTERVAL #{settleSeconds} SECOND "
            + "ORDER BY txn_id DESC LIMIT 1")
    Long newestSettledTxnId(@Param("settleSeconds") int settleSeconds);

    /** Moves the watermark only if nobody else has since: the row count is the claim. */
    @Update("UPDATE external_announcement_cursor SET last_txn_id = #{to} WHERE id = 1 AND last_txn_id = #{from}")
    int claim(@Param("from") long from, @Param("to") long to);

    /** The next transactions written by {@code system} in {@code (after, upTo]}, no older than {@code maxAgeSeconds}. */
    @Select("SELECT txn_id FROM ledger_txns WHERE txn_id > #{after} AND txn_id <= #{upTo} "
            + "AND plugin_system = #{system} AND trade_time >= NOW() - INTERVAL #{maxAgeSeconds} SECOND "
            + "ORDER BY txn_id LIMIT #{limit}")
    List<Long> externalTxnIds(
            @Param("after") long after,
            @Param("upTo") long upTo,
            @Param("system") String system,
            @Param("maxAgeSeconds") int maxAgeSeconds,
            @Param("limit") int limit);

    /** The fine recorded for this transaction when it was issued through an API key. */
    @Select("SELECT fine_id FROM government_fines WHERE txn_id = #{txnId} AND api_key_id IS NOT NULL")
    Long apiFineId(@Param("txnId") long txnId);

    @Select("SELECT a.owner_uuid_bin AS owner, p.amount AS amount, "
            + "(SELECT sa.display_name FROM ledger_postings dp JOIN accounts sa ON sa.account_id = dp.account_id "
            + "  WHERE dp.txn_id = p.txn_id AND dp.amount < 0 ORDER BY dp.posting_id LIMIT 1) AS sender "
            + "FROM ledger_postings p JOIN accounts a ON a.account_id = p.account_id AND a.account_type = 'PERSONAL' "
            + "WHERE p.txn_id = #{txnId} AND p.amount > 0 ORDER BY p.posting_id")
    @ConstructorArgs({
        @Arg(column = "owner", javaType = UUID.class),
        @Arg(column = "amount", javaType = BigDecimal.class),
        @Arg(column = "sender", javaType = String.class)
    })
    List<Credit> personalCredits(@Param("txnId") long txnId);
}
