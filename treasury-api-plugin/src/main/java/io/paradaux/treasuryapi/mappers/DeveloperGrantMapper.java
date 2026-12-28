package io.paradaux.treasuryapi.mappers;

import io.paradaux.treasuryapi.model.apps.App;
import io.paradaux.treasuryapi.model.apps.Grant;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.model.apps.WaitingGrant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Developer app grants (V79, wiki/developer-apps.md). Callers check the availability
 * gate before any query here on a V79 table. The gate queries themselves read only
 * tables that predate V79.
 */
@Mapper
public interface DeveloperGrantMapper {

    // Mirrors resolveAuthorization in economy-explorer/lib/sql/role.ts, including
    // activeGroupMembership from lib/sql/group-membership.ts: keep the three in step.
    String ACTIVE_MEMBERSHIP = """
            (gm.source = 'manual' OR (
              gm.synced_at > CURRENT_TIMESTAMP - INTERVAL 1 HOUR AND (
                (gm.source = 'luckperms' AND EXISTS (
                  SELECT 1 FROM explorer_group g WHERE g.group_id = gm.group_id AND g.luckperms_node IS NOT NULL
                )) OR (gm.source IN ('business', 'realty') AND EXISTS (
                  SELECT 1 FROM explorer_group_sync s WHERE s.group_id = gm.group_id AND s.source = gm.source
                    AND BINARY s.selector = BINARY gm.sync_selector
                ))
              )
            ))
            """;

    String OPEN = """
            g.created_at > CURRENT_TIMESTAMP(3) - INTERVAL 24 HOUR
              AND (g.expires_at IS NULL OR g.expires_at > CURRENT_TIMESTAMP(3))
            """;

    String APP_NAME = """
            (SELECT v.name FROM developer_app_version v
              WHERE v.app_id = a.app_id
                AND (a.live_version_id IS NULL OR v.version_id = a.live_version_id)
              ORDER BY v.version_id DESC LIMIT 1)
            """;

    // ---- Availability gate ----

    @Select("SELECT EXISTS (SELECT 1 FROM explorer_role_permission p "
            + "WHERE p.permission = 'apps.preview' AND (p.role_key = 'player' "
            + "OR EXISTS (SELECT 1 FROM explorer_role r "
            + "WHERE r.role = p.role_key AND r.player_uuid_bin = #{player}) "
            + "OR EXISTS (SELECT 1 FROM explorer_group_capability gc "
            + "JOIN explorer_group_member gm ON gm.group_id = gc.group_id "
            + "JOIN explorer_group g ON g.group_id = gm.group_id "
            + "WHERE gc.capability = p.role_key AND gm.player_uuid_bin = #{player} AND "
            + ACTIVE_MEMBERSHIP
            + ")))")
    boolean holdsPreview(@Param("player") UUID player);

    /** Everyone who holds {@code apps.preview} by a stored role, so the session poll asks once. */
    @Select("SELECT r.player_uuid_bin FROM explorer_role r "
            + "JOIN explorer_role_permission p ON p.role_key = r.role AND p.permission = 'apps.preview' "
            + "UNION SELECT gm.player_uuid_bin FROM explorer_group_capability gc "
            + "JOIN explorer_role_permission p ON p.role_key = gc.capability AND p.permission = 'apps.preview' "
            + "JOIN explorer_group_member gm ON gm.group_id = gc.group_id "
            + "JOIN explorer_group g ON g.group_id = gm.group_id WHERE "
            + ACTIVE_MEMBERSHIP)
    List<UUID> listPreviewHolders();

    @Select("SELECT EXISTS (SELECT 1 FROM explorer_role_permission "
            + "WHERE permission = 'apps.preview' AND role_key = 'player')")
    boolean everyoneHoldsPreview();

    // ---- Reads ----

    @Select("SELECT g.public_id, " + APP_NAME + " AS app_name, "
            + "COALESCE(f.display_name, p.current_name) AS owner_name, "
            + "g.account_id, ac.display_name AS account_name, "
            + "g.payment_limit, g.daily_limit, g.expires_at "
            + "FROM developer_app_grant g "
            + "JOIN developer_app a ON a.app_id = g.app_id "
            + "LEFT JOIN firm f ON f.firm_id = a.owner_firm_id "
            + "LEFT JOIN economy_players p ON p.player_uuid_bin = a.responsible_uuid_bin "
            + "LEFT JOIN accounts ac ON ac.account_id = g.account_id "
            + "WHERE g.approver_uuid_bin = #{player} AND g.status = 'PENDING' AND "
            + OPEN
            + " ORDER BY g.grant_id")
    List<PendingGrant> listPending(@Param("player") UUID player);

    @Select("SELECT g.approver_uuid_bin AS approver_uuid, g.public_id FROM developer_app_grant g "
            + "WHERE g.status = 'PENDING' AND " + OPEN + " ORDER BY g.grant_id")
    List<WaitingGrant> listWaiting();

    @Select("SELECT grant_id FROM developer_app_grant WHERE public_id = #{publicId} AND approver_uuid_bin = #{player}")
    Long findGrantId(@Param("publicId") String publicId, @Param("player") UUID player);

    @Select("SELECT app_id FROM developer_app_grant WHERE grant_id = #{grantId}")
    long findAppId(@Param("grantId") long grantId);

    @Select("SELECT app_id FROM developer_app WHERE app_id = #{appId} FOR UPDATE")
    Long lockApp(@Param("appId") long appId);

    @Select("SELECT g.grant_id, g.public_id, g.app_id, g.account_id, g.firm_id, "
            + "g.approver_uuid_bin AS approver_uuid, g.permissions, g.payment_limit, g.daily_limit, "
            + "g.status, g.customer_ref, g.expires_at, (" + OPEN + ") AS open "
            + "FROM developer_app_grant g "
            + "WHERE g.grant_id = #{grantId} FOR UPDATE")
    Grant lockGrant(@Param("grantId") long grantId);

    @Select("SELECT g.grant_id, g.public_id, g.app_id, g.account_id, g.firm_id, "
            + "g.approver_uuid_bin AS approver_uuid, g.permissions, g.payment_limit, g.daily_limit, "
            + "g.status, g.customer_ref, g.expires_at "
            + "FROM developer_app_grant g "
            + "WHERE g.app_id = #{appId} AND g.account_id = #{accountId} AND g.status = 'ACTIVE' "
            + "AND g.grant_id <> #{grantId} FOR UPDATE")
    List<Grant> lockOtherActive(
            @Param("appId") long appId, @Param("accountId") int accountId, @Param("grantId") long grantId);

    @Select("SELECT a.public_id, a.owner_firm_id, a.responsible_uuid_bin AS responsible_uuid, a.status, "
            + "a.live_version_id, " + APP_NAME + " AS name "
            + "FROM developer_app a WHERE a.app_id = #{appId}")
    App findApp(@Param("appId") long appId);

    @Select("SELECT EXISTS (SELECT 1 FROM explorer_identity WHERE player_uuid_bin = #{player})")
    boolean hasIdentity(@Param("player") UUID player);

    @Select("SELECT EXISTS (SELECT 1 FROM firm WHERE firm_id = #{firmId} "
            + "AND proprietor_uuid_bin = #{player} AND is_archived = 0)")
    boolean isActiveProprietor(@Param("firmId") int firmId, @Param("player") UUID player);

    @Select("SELECT EXISTS (SELECT 1 FROM accounts WHERE account_id = #{accountId} "
            + "AND account_type = 'PERSONAL' AND owner_uuid_bin = #{player} AND is_archived = 0)")
    boolean ownsPersonalAccount(@Param("accountId") int accountId, @Param("player") UUID player);

    @Select("SELECT EXISTS (SELECT 1 FROM firm_accounts fa "
            + "JOIN accounts ac ON ac.account_id = fa.account_id "
            + "WHERE fa.firm_id = #{firmId} AND fa.account_id = #{accountId} AND fa.removed_at IS NULL "
            + "AND ac.account_type = 'BUSINESS' AND ac.is_archived = 0)")
    boolean isFirmAccount(@Param("accountId") int accountId, @Param("firmId") int firmId);

    @Select("SELECT current_name FROM economy_players WHERE player_uuid_bin = #{player}")
    String playerName(@Param("player") UUID player);

    @Select("SELECT display_name FROM accounts WHERE account_id = #{accountId}")
    String accountName(@Param("accountId") int accountId);

    @Select("SELECT EXISTS (SELECT 1 FROM developer_app_webhook WHERE app_id = #{appId} AND active = 1)")
    boolean hasActiveWebhook(@Param("appId") long appId);

    // ---- Writes ----

    @Update("UPDATE developer_app_grant SET status = 'ACTIVE', confirmed_at = CURRENT_TIMESTAMP(3) "
            + "WHERE grant_id = #{grantId} AND status = 'PENDING'")
    int activate(@Param("grantId") long grantId);

    @Update("UPDATE developer_app_grant SET status = #{status}, ended_at = CURRENT_TIMESTAMP(3), "
            + "ended_by = #{by}, end_reason = #{reason} WHERE grant_id = #{grantId}")
    int end(
            @Param("grantId") long grantId,
            @Param("status") String status,
            @Param("by") UUID by,
            @Param("reason") String reason);

    @Insert("INSERT INTO developer_app_event (public_id, app_id, grant_id, event_type, actor_uuid_bin, "
            + "payload, delivery_status, next_attempt_at) VALUES (#{publicId}, #{appId}, #{grantId}, #{type}, "
            + "#{actor}, #{payload}, IF(#{deliver}, 'PENDING', 'NONE'), IF(#{deliver}, CURRENT_TIMESTAMP(3), NULL))")
    void insertEvent(
            @Param("publicId") String publicId,
            @Param("appId") long appId,
            @Param("grantId") long grantId,
            @Param("type") String type,
            @Param("actor") UUID actor,
            @Param("payload") String payload,
            @Param("deliver") boolean deliver);
}
