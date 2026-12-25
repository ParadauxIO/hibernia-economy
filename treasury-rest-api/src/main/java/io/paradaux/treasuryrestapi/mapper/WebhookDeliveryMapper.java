package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.DueDelivery;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface WebhookDeliveryMapper {

    /**
     * Enqueues a delivery. {@code INSERT IGNORE} + the UNIQUE (subscription_id,
     * txn_id) makes this idempotent, so a re-scanned transaction never
     * double-delivers.
     */
    @Insert("INSERT IGNORE INTO webhook_delivery (subscription_id, txn_id, account_id) "
            + "VALUES (#{subscriptionId}, #{txnId}, #{accountId})")
    int enqueue(
            @Param("subscriptionId") long subscriptionId,
            @Param("txnId") long txnId,
            @Param("accountId") long accountId);

    /**
     * Deliveries due now, joined to their (still-active, still-authorised) subscription and the
     * matched posting/transaction for the payload. Inactive/deleted
     * subscriptions drop out of the join and are simply skipped. The posting's
     * counterparty is attached to the due batch afterwards (see
     * {@link LedgerMapper#SELECT_WITH_COUNTERPARTY}) so it can't disturb the
     * idx_delivery_due plan.
     */
    default List<DueDelivery> findDue(int limit, boolean governmentEnabled) {
        return granularEnabled() ? findDueLive(limit, governmentEnabled) : findDueLegacy(limit, governmentEnabled);
    }

    @Select("SELECT EXISTS(SELECT 1 FROM feature_flags WHERE name='business.permissions.enabled' AND enabled=1)")
    boolean granularEnabled();

    final class DueQuery {
        private DueQuery() {}

        /** Most due rows one subscription contributes to a single batch. */
        static final int PER_SUBSCRIPTION = 20;

        private static final String QUERY = "SELECT h.*, "
                + "       ca.account_id AS counterpartyAccountId, ca.account_type AS counterpartyAccountType, "
                + "       ca.display_name AS counterpartyDisplayName, ca.owner_uuid_bin AS counterpartyOwnerUuidBin "
                + "FROM ("
                + "SELECT x.* FROM ("
                + "SELECT d.delivery_id AS deliveryId, d.subscription_id AS subscriptionId, d.txn_id AS txnId, "
                + " d.debit_event AS debitEvent,d.mandate_id AS mandateId,d.collection_id AS collectionId, "
                + "       d.account_id AS accountId, d.attempts, d.next_attempt_at AS nextAttemptAt, "
                + "       s.target_url AS targetUrl, s.secret, s.key_type AS keyType, s.api_key_id AS apiKeyId, "
                + "       lp.posting_id AS postingId, lp.amount, lp.memo, "
                + "       lt.message, lt.settlement_time AS settlementTime, "
                + "       lt.initiator_uuid_bin AS initiatorUuidBin, lt.plugin_system AS pluginSystem, "
                + "       ROW_NUMBER() OVER (PARTITION BY d.subscription_id "
                + "           ORDER BY d.next_attempt_at ASC, d.delivery_id ASC) AS subscriptionRank "
                + "FROM webhook_delivery d "
                + "JOIN %s s ON s.subscription_id = d.subscription_id AND s.active = 1 "
                + "LEFT JOIN ledger_postings lp ON lp.txn_id = d.txn_id AND lp.account_id = d.account_id "
                + "LEFT JOIN ledger_txns lt ON lt.txn_id = d.txn_id "
                // idx_delivery_due (status, next_attempt_at): the status equality lets the
                // index's next_attempt_at column satisfy the sort (due-order, oldest first);
                // delivery_id breaks ties deterministically.
                + "WHERE d.status = 'PENDING' AND d.next_attempt_at <= NOW() "
                // Only webhooks created through a government API key wait for the release
                // flag; Explorer-managed government webhooks (api_key_id NULL) predate it (PAR-561).
                + "AND (#{governmentEnabled} = TRUE OR s.key_type <> 'GOVERNMENT' OR s.api_key_id IS NULL) "
                // A queued delivery is only sent while its subscription's key and owner still
                // have access, whatever the permissions flag says (ADT-236).
                + "AND %a "
                // One subscription takes at most PER_SUBSCRIPTION rows of a batch, so every
                // subscription with due rows gets a share of it (ADT-270).
                + ") x WHERE x.subscriptionRank <= " + PER_SUBSCRIPTION + " "
                + "ORDER BY x.nextAttemptAt ASC, x.deliveryId ASC LIMIT #{limit}"
                + ") h "
                + "LEFT JOIN ledger_postings cp ON cp.posting_id = ("
                + "    SELECT MIN(o.posting_id) FROM ledger_postings o "
                + "    WHERE o.txn_id = h.txnId AND o.posting_id <> h.postingId) "
                + "LEFT JOIN accounts ca ON ca.account_id = cp.account_id "
                + "ORDER BY h.nextAttemptAt ASC, h.deliveryId ASC";

        public static String live() {
            return QUERY.replace("%s", "authorized_webhook")
                    .replace("%a", WebhookSubscriptionMapper.CURRENT_ACCESS_LIVE);
        }

        public static String legacy() {
            return QUERY.replace("%s", "webhook_subscription")
                    .replace("%a", WebhookSubscriptionMapper.CURRENT_ACCESS_LEGACY);
        }
    }

    @org.apache.ibatis.annotations.SelectProvider(type = DueQuery.class, method = "live")
    List<DueDelivery> findDueLive(@Param("limit") int limit, @Param("governmentEnabled") boolean governmentEnabled);

    @org.apache.ibatis.annotations.SelectProvider(type = DueQuery.class, method = "legacy")
    List<DueDelivery> findDueLegacy(@Param("limit") int limit, @Param("governmentEnabled") boolean governmentEnabled);

    @Update("UPDATE webhook_delivery SET status = 'DELIVERED', attempts = attempts + 1, "
            + "http_status = #{httpStatus}, last_error = NULL WHERE delivery_id = #{id}")
    int markDelivered(@Param("id") long id, @Param("httpStatus") Integer httpStatus);

    /** Keeps the delivery PENDING and schedules the next attempt {@code delaySeconds} out. */
    @Update("UPDATE webhook_delivery SET attempts = attempts + 1, http_status = #{httpStatus}, "
            + "last_error = #{error}, next_attempt_at = NOW() + INTERVAL #{delaySeconds} SECOND "
            + "WHERE delivery_id = #{id}")
    int markRetry(
            @Param("id") long id,
            @Param("httpStatus") Integer httpStatus,
            @Param("error") String error,
            @Param("delaySeconds") long delaySeconds);

    /** Records a rate-limited send without using an attempt; {@link #deferSubscription} schedules the retry. */
    @Update("UPDATE webhook_delivery SET http_status = #{httpStatus}, last_error = #{error} WHERE delivery_id = #{id}")
    int markRateLimited(@Param("id") long id, @Param("httpStatus") Integer httpStatus, @Param("error") String error);

    /**
     * Moves every pending delivery of a subscription to at least {@code delaySeconds}
     * from now, so a rate-limited endpoint drops out of the due batch until its
     * window resets and other subscriptions are served meanwhile.
     */
    @Update(
            "UPDATE webhook_delivery SET next_attempt_at = GREATEST(next_attempt_at, NOW() + INTERVAL #{delaySeconds} SECOND) "
                    + "WHERE subscription_id = #{subscriptionId} AND status = 'PENDING'")
    int deferSubscription(@Param("subscriptionId") long subscriptionId, @Param("delaySeconds") long delaySeconds);

    @Update("UPDATE webhook_delivery SET status = 'FAILED', attempts = attempts + 1, "
            + "http_status = #{httpStatus}, last_error = #{error} WHERE delivery_id = #{id}")
    int markFailed(@Param("id") long id, @Param("httpStatus") Integer httpStatus, @Param("error") String error);
}
