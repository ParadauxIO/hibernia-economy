package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.apps.AppGrant;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Customer grants (V79). Times are UTC. A grant is <em>expired</em> past its
 * {@code expires_at}, or when it is still pending 24 hours after it was made; it is
 * treated as such before the scheduled tick records it.
 */
@Mapper
public interface AppGrantMapper {

    String EXPIRED = "((g.expires_at IS NOT NULL AND g.expires_at <= UTC_TIMESTAMP(3)) "
            + "OR (g.status = 'PENDING' AND g.created_at <= CURRENT_TIMESTAMP(3) - INTERVAL 24 HOUR))";

    String SELECT = "SELECT g.grant_id, g.public_id, g.app_id, g.account_id, g.firm_id, "
            + "g.approver_uuid_bin AS approver_uuid, g.permissions, g.payment_limit, g.daily_limit, g.status, "
            + "g.customer_ref, g.expires_at, " + EXPIRED + " AS expired, "
            + "a.display_name AS account_name, p.current_name AS player_name "
            + "FROM developer_app_grant g "
            + "LEFT JOIN accounts a ON a.account_id = g.account_id "
            + "LEFT JOIN economy_players p ON p.player_uuid_bin = g.approver_uuid_bin ";

    @Select(SELECT + "WHERE g.grant_id = #{grantId}")
    AppGrant findById(long grantId);

    @Select(SELECT + "WHERE g.public_id = #{publicId}")
    AppGrant findByPublicId(String publicId);

    /** Locks the grant row only; read the grant again afterwards. */
    @Select("SELECT grant_id FROM developer_app_grant WHERE grant_id = #{grantId} FOR UPDATE")
    Long lock(long grantId);

    @Select(SELECT + "WHERE g.app_id = #{appId} AND g.grant_id > #{after} ORDER BY g.grant_id LIMIT #{limit}")
    List<AppGrant> page(@Param("appId") long appId, @Param("after") long after, @Param("limit") int limit);

    @Select(SELECT + "WHERE g.app_id = #{appId} AND g.status IN ('PENDING','ACTIVE') ORDER BY g.grant_id")
    List<AppGrant> liveForApp(long appId);

    @Select(SELECT + "WHERE g.app_id = #{appId} AND g.account_id = #{accountId} "
            + "AND g.status IN ('PENDING','ACTIVE') ORDER BY g.grant_id")
    List<AppGrant> liveForAccount(@Param("appId") long appId, @Param("accountId") long accountId);

    @Select("SELECT g.grant_id FROM developer_app_grant g WHERE g.status IN ('PENDING','ACTIVE') AND " + EXPIRED
            + " ORDER BY g.grant_id LIMIT #{limit}")
    List<Long> findExpired(int limit);

    @Options(useGeneratedKeys = true, keyProperty = "holder.grantId", keyColumn = "grant_id")
    @Insert("INSERT INTO developer_app_grant (public_id, app_id, account_id, firm_id, approver_uuid_bin, permissions, "
            + "payment_limit, daily_limit, status, customer_ref, confirmed_at, expires_at) VALUES (#{g.publicId}, "
            + "#{g.appId}, #{g.accountId}, #{g.firmId}, #{g.approverUuid}, #{g.permissions}, #{g.paymentLimit}, "
            + "#{g.dailyLimit}, #{g.status}, #{g.customerRef}, "
            + "IF(#{g.status} = 'ACTIVE', UTC_TIMESTAMP(3), NULL), "
            + "IF(#{days} IS NULL, NULL, UTC_TIMESTAMP(3) + INTERVAL #{days} DAY))")
    void insert(@Param("holder") AppGrant holder, @Param("g") AppGrant grant, @Param("days") Integer days);

    @Update("UPDATE developer_app_grant SET status = #{status}, ended_at = UTC_TIMESTAMP(3), ended_by = #{by}, "
            + "end_reason = #{reason} WHERE grant_id = #{grantId} AND status IN ('PENDING','ACTIVE')")
    int end(
            @Param("grantId") long grantId,
            @Param("status") String status,
            @Param("by") UUID by,
            @Param("reason") String reason);

    @Update("UPDATE developer_app_grant SET payment_limit = #{paymentLimit}, daily_limit = #{dailyLimit} "
            + "WHERE grant_id = #{grantId}")
    void updateLimits(
            @Param("grantId") long grantId,
            @Param("paymentLimit") BigDecimal paymentLimit,
            @Param("dailyLimit") BigDecimal dailyLimit);

    /**
     * Counts a payment against the caps. 0 when the grant is not active or a cap would be
     * exceeded. {@code spent} is assigned before {@code spent_day}, so it sees the old day.
     */
    @Update("UPDATE developer_app_grant SET spent = IF(spent_day = UTC_DATE(), spent, 0) + #{amount}, "
            + "spent_day = UTC_DATE(), last_used_at = UTC_TIMESTAMP(3) "
            + "WHERE grant_id = #{grantId} AND status = 'ACTIVE' "
            + "AND payment_limit >= #{amount} "
            + "AND daily_limit >= IF(spent_day = UTC_DATE(), spent, 0) + #{amount}")
    int spend(@Param("grantId") long grantId, @Param("amount") BigDecimal amount);

    /** Records a use, at most once a minute. */
    @Update("UPDATE developer_app_grant SET last_used_at = UTC_TIMESTAMP(3) WHERE grant_id = #{grantId} "
            + "AND (last_used_at IS NULL OR last_used_at <= UTC_TIMESTAMP(3) - INTERVAL 1 MINUTE)")
    void touch(long grantId);

    // ── account eligibility ─────────────────────────────────────────────────

    /** The unarchived PERSONAL account belongs to the player. */
    @Select("SELECT EXISTS (SELECT 1 FROM accounts WHERE account_id = #{accountId} AND account_type = 'PERSONAL' "
            + "AND is_archived = 0 AND owner_uuid_bin = #{player})")
    boolean ownsPersonalAccount(@Param("accountId") long accountId, @Param("player") UUID player);

    /** The unarchived BUSINESS account belongs to the firm, and the player is its active proprietor. */
    @Select("SELECT EXISTS (SELECT 1 FROM accounts a "
            + "JOIN firm_accounts fa ON fa.account_id = a.account_id AND fa.removed_at IS NULL "
            + "JOIN firm f ON f.firm_id = fa.firm_id AND f.is_archived = 0 "
            + "WHERE a.account_id = #{accountId} AND a.account_type = 'BUSINESS' AND a.is_archived = 0 "
            + "AND f.firm_id = #{firmId} AND f.proprietor_uuid_bin = #{player})")
    boolean proprietorOfFirmAccount(
            @Param("accountId") long accountId, @Param("firmId") long firmId, @Param("player") UUID player);

    @Select("SELECT fa.firm_id FROM firm_accounts fa WHERE fa.account_id = #{accountId} AND fa.removed_at IS NULL "
            + "LIMIT 1")
    Long firmOfAccount(long accountId);
}
