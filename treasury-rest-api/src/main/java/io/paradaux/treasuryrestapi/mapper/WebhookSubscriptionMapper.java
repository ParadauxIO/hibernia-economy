package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.SubscriptionMatch;
import io.paradaux.treasuryrestapi.model.WebhookSubscription;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface WebhookSubscriptionMapper {

    /**
     * Whether the owner of subscription {@code s} is still tied to its account (ADT-236).
     * Mirrors what each kind of subscription needed when it was created: a PERSONAL
     * account's current owner; a firm account's current proprietor (or, for an account
     * no firm holds, its owner); a government or system account's owner or a holder of
     * spend access (a member or authorizer, directly or through a synced group).
     * Only meaningful for rows with {@code firm_id IS NULL}.
     */
    String ACCOUNT_TIE = "EXISTS (SELECT 1 FROM accounts a WHERE a.account_id = s.account_id AND ("
            + "(a.account_type = 'PERSONAL' AND a.owner_uuid_bin = s.owner_uuid_bin) "
            + "OR (a.account_type = 'BUSINESS' AND ("
            + "EXISTS (SELECT 1 FROM firm_accounts fa JOIN firm pf ON pf.firm_id = fa.firm_id "
            + "WHERE fa.account_id = a.account_id AND fa.removed_at IS NULL "
            + "AND pf.proprietor_uuid_bin = s.owner_uuid_bin) "
            + "OR (a.owner_uuid_bin = s.owner_uuid_bin AND NOT EXISTS (SELECT 1 FROM firm_accounts fx "
            + "WHERE fx.account_id = a.account_id AND fx.removed_at IS NULL)))) "
            + "OR (a.account_type IN ('GOVERNMENT','SYSTEM') AND ("
            + "a.owner_uuid_bin = s.owner_uuid_bin "
            + "OR EXISTS (SELECT 1 FROM account_access x WHERE x.account_id = a.account_id "
            + "AND x.subject_uuid_bin = s.owner_uuid_bin AND x.removed_at IS NULL "
            + "AND x.level IN ('MEMBER','AUTHORIZER')) "
            + "OR EXISTS (SELECT 1 FROM account_group_access g JOIN explorer_lp_group_member gm "
            + "ON gm.lp_group = g.lp_group WHERE g.account_id = a.account_id AND g.removed_at IS NULL "
            + "AND g.level IN ('MEMBER','AUTHORIZER') AND gm.player_uuid_bin = s.owner_uuid_bin)))))";

    /**
     * Current-access rule for subscription rows read from {@code webhook_subscription}
     * (alias {@code s}) while granular firm permissions are off (ADT-236): a key that
     * created the row is not revoked, and the owner still holds what creating it needed.
     * A firm row made with a key needs the current proprietor; a firm row made in the
     * Explorer needs the proprietor or a current employee whose role carries the
     * financial access the Explorer's firm gate uses (the {@code firm_financial_access_web}
     * rule while the flag is off, written out here so the lookups stay on indexes).
     */
    String CURRENT_ACCESS_LEGACY =
            "COALESCE((SELECT k.revoked FROM api_keys k WHERE k.key_id = s.api_key_id), 0) = 0 AND ("
                    + "(s.firm_id IS NULL AND " + ACCOUNT_TIE + ") OR (s.firm_id IS NOT NULL AND EXISTS ("
                    + "SELECT 1 FROM firm f WHERE f.firm_id = s.firm_id AND (f.proprietor_uuid_bin = s.owner_uuid_bin "
                    + "OR (s.api_key_id IS NULL AND EXISTS (SELECT 1 FROM firm_employee e "
                    + "JOIN firm_role r ON r.role_id = e.role_id AND r.firm_id = e.firm_id AND r.deleted_at IS NULL "
                    + "JOIN firm_role_permission p ON p.role_id = r.role_id AND p.deleted_at IS NULL "
                    + "WHERE e.firm_id = s.firm_id AND e.player_uuid_bin = s.owner_uuid_bin AND e.left_at IS NULL "
                    + "AND p.permission IN ('FINANCIAL','ADMIN')))))))";

    /**
     * Extra rule on top of the {@code authorized_webhook} view (which already checks
     * the key and the firm): account-scoped rows must also still be tied to their account.
     */
    String CURRENT_ACCESS_LIVE = "(s.firm_id IS NOT NULL OR " + ACCOUNT_TIE + ")";

    String COLS = "subscription_id, api_key_id AS apiKeyId, owner_uuid_bin AS ownerUuid, key_type AS keyType, "
            + "account_id AS accountId, firm_id AS firmId, target_url AS targetUrl, secret, active, "
            + "consecutive_failures AS consecutiveFailures, disabled_at AS disabledAt, "
            + "created_at AS createdAt, updated_at AS updatedAt";

    @Options(useGeneratedKeys = true, keyProperty = "subscriptionId", keyColumn = "subscription_id")
    @Insert("INSERT INTO webhook_subscription "
            + "(api_key_id, owner_uuid_bin, key_type, account_id, firm_id, target_url, secret) "
            + "VALUES (#{apiKeyId}, #{ownerUuid}, #{keyType}, #{accountId}, #{firmId}, #{targetUrl}, #{secret})")
    void insert(WebhookSubscription sub);

    @Select("SELECT " + COLS + " FROM webhook_subscription WHERE subscription_id = #{id}")
    WebhookSubscription findById(@Param("id") long id);

    @Select("SELECT " + COLS + " FROM webhook_subscription WHERE api_key_id = #{apiKeyId} ORDER BY subscription_id")
    List<WebhookSubscription> listByApiKey(@Param("apiKeyId") long apiKeyId);

    @Select("SELECT COUNT(*) FROM webhook_subscription WHERE api_key_id = #{apiKeyId}")
    int countByApiKey(@Param("apiKeyId") long apiKeyId);

    /**
     * Updates the target URL and active flag. Re-activating ({@code active=1})
     * clears the failure counter and {@code disabled_at} so a fixed endpoint
     * resumes cleanly.
     */
    @Update("UPDATE webhook_subscription "
            + "SET target_url = #{targetUrl}, active = #{active}, "
            + "    consecutive_failures = IF(#{active}, 0, consecutive_failures), "
            + "    disabled_at = IF(#{active}, NULL, disabled_at) "
            + "WHERE subscription_id = #{id}")
    int update(@Param("id") long id, @Param("targetUrl") String targetUrl, @Param("active") boolean active);

    @Delete("DELETE FROM webhook_subscription WHERE subscription_id = #{id}")
    int delete(@Param("id") long id);

    // ── ADT-14 / ADT-230: admin mutators. Each has an owner-scoped statement, which changes the row
    //    only if that owner has it, and a fleet statement, which takes no owner. ──

    @Update("UPDATE webhook_subscription SET active = #{active}, consecutive_failures = IF(#{active}, "
            + "0, consecutive_failures), disabled_at = IF(#{active}, NULL, disabled_at) WHERE "
            + "subscription_id = #{id} AND owner_uuid_bin = #{ownerUuid}")
    int setActiveForOwner(@Param("id") long id, @Param("ownerUuid") UUID ownerUuid, @Param("active") boolean active);

    @Update("UPDATE webhook_subscription SET active = #{active}, consecutive_failures = IF(#{active}, "
            + "0, consecutive_failures), disabled_at = IF(#{active}, NULL, disabled_at) WHERE "
            + "subscription_id = #{id}")
    int setActiveAnyOwner(@Param("id") long id, @Param("active") boolean active);

    @Update("UPDATE webhook_subscription SET target_url = #{targetUrl} WHERE subscription_id = #{id} "
            + "AND owner_uuid_bin = #{ownerUuid}")
    int setUrlForOwner(@Param("id") long id, @Param("ownerUuid") UUID ownerUuid, @Param("targetUrl") String targetUrl);

    @Update("UPDATE webhook_subscription SET target_url = #{targetUrl} WHERE subscription_id = #{id}")
    int setUrlAnyOwner(@Param("id") long id, @Param("targetUrl") String targetUrl);

    @Update("UPDATE webhook_subscription SET secret = #{secret} WHERE subscription_id = #{id} AND "
            + "owner_uuid_bin = #{ownerUuid}")
    int setSecretForOwner(@Param("id") long id, @Param("ownerUuid") UUID ownerUuid, @Param("secret") String secret);

    @Update("UPDATE webhook_subscription SET secret = #{secret} WHERE subscription_id = #{id}")
    int setSecretAnyOwner(@Param("id") long id, @Param("secret") String secret);

    @Delete("DELETE FROM webhook_subscription WHERE subscription_id = #{id} AND owner_uuid_bin = " + "#{ownerUuid}")
    int deleteForOwner(@Param("id") long id, @Param("ownerUuid") UUID ownerUuid);

    @Delete("DELETE FROM webhook_subscription WHERE subscription_id = #{id}")
    int deleteAnyOwner(@Param("id") long id);

    // ── Dispatcher: match new transactions' accounts to active subscriptions ──

    @Select("<script>"
            + "SELECT s.subscription_id AS subscriptionId, s.account_id AS accountId "
            + "FROM webhook_subscription s "
            + "WHERE s.active = 1 AND s.account_id IN "
            + "<foreach item='id' collection='accountIds' open='(' separator=',' close=')'>#{id}</foreach>"
            + " AND " + CURRENT_ACCESS_LEGACY
            + "</script>")
    List<SubscriptionMatch> findAccountMatchesLegacy(@Param("accountIds") List<Long> accountIds);

    @Select("<script>"
            + "SELECT s.subscription_id AS subscriptionId, s.account_id AS accountId "
            + "FROM authorized_webhook s "
            + "WHERE s.active = 1 AND s.account_id IN "
            + "<foreach item='id' collection='accountIds' open='(' separator=',' close=')'>#{id}</foreach>"
            + " AND " + CURRENT_ACCESS_LIVE
            + "</script>")
    List<SubscriptionMatch> findAccountMatchesLive(@Param("accountIds") List<Long> accountIds);

    /**
     * Active subscriptions directly scoped (PERSONAL/GOVERNMENT) to any of the given
     * accounts whose key and owner still have access (ADT-236), whatever the
     * permissions flag says.
     */
    default List<SubscriptionMatch> findAccountMatches(List<Long> accountIds) {
        return granularEnabled() ? findAccountMatchesLive(accountIds) : findAccountMatchesLegacy(accountIds);
    }

    /** Active BUSINESS subscriptions whose firm currently owns any of the given accounts. */
    default List<SubscriptionMatch> findFirmMatches(List<Long> accountIds) {
        return granularEnabled() ? findFirmMatchesLive(accountIds) : findFirmMatchesLegacy(accountIds);
    }

    @Select("SELECT EXISTS(SELECT 1 FROM feature_flags WHERE name='business.permissions.enabled' AND enabled=1)")
    boolean granularEnabled();

    @Select("<script>"
            + "SELECT s.subscription_id AS subscriptionId, fa.account_id AS accountId "
            + "FROM authorized_webhook s "
            + "JOIN firm_accounts fa ON fa.firm_id = s.firm_id AND fa.removed_at IS NULL "
            + "WHERE s.active = 1 AND s.firm_id IS NOT NULL AND fa.account_id IN "
            + "<foreach item='id' collection='accountIds' open='(' separator=',' close=')'>#{id}</foreach>"
            + "</script>")
    List<SubscriptionMatch> findFirmMatchesLive(@Param("accountIds") List<Long> accountIds);

    @Select("<script>"
            + "SELECT s.subscription_id AS subscriptionId, fa.account_id AS accountId "
            + "FROM webhook_subscription s "
            + "JOIN firm_accounts fa ON fa.firm_id = s.firm_id AND fa.removed_at IS NULL "
            + "WHERE s.active = 1 AND s.firm_id IS NOT NULL AND fa.account_id IN "
            + "<foreach item='id' collection='accountIds' open='(' separator=',' close=')'>#{id}</foreach>"
            + " AND " + CURRENT_ACCESS_LEGACY
            + "</script>")
    List<SubscriptionMatch> findFirmMatchesLegacy(@Param("accountIds") List<Long> accountIds);

    // ── Dispatcher: delivery health ──────────────────────────────────────────

    @Update("UPDATE webhook_subscription SET consecutive_failures = consecutive_failures + 1 "
            + "WHERE subscription_id = #{id}")
    int incrementFailures(@Param("id") long id);

    @Update("UPDATE webhook_subscription SET consecutive_failures = 0 "
            + "WHERE subscription_id = #{id} AND consecutive_failures <> 0")
    int resetFailures(@Param("id") long id);

    /** Auto-disables a subscription once it has failed too many times in a row. */
    @Update("UPDATE webhook_subscription SET active = 0, disabled_at = NOW() "
            + "WHERE subscription_id = #{id} AND active = 1 AND consecutive_failures >= #{threshold}")
    int disableIfOverThreshold(@Param("id") long id, @Param("threshold") long threshold);
}
