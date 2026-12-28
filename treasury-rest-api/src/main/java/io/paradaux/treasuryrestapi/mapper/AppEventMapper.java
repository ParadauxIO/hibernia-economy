package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.DueDelivery;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** App history and the outbox the webhook dispatcher drains (V79). */
@Mapper
public interface AppEventMapper {

    @Insert("INSERT INTO developer_app_event (public_id, app_id, grant_id, event_type, actor_uuid_bin, payload, "
            + "delivery_status, next_attempt_at) "
            + "SELECT #{publicId}, #{appId}, #{grantId}, #{type}, #{actor}, #{payload}, "
            + "IF(EXISTS (SELECT 1 FROM developer_app_webhook WHERE app_id = #{appId} AND active = 1), "
            + "'PENDING', 'NONE'), CURRENT_TIMESTAMP(3)")
    void insert(
            @Param("publicId") String publicId,
            @Param("appId") long appId,
            @Param("grantId") Long grantId,
            @Param("type") String type,
            @Param("actor") UUID actor,
            @Param("payload") String payload);

    @Select("SELECT EXISTS (SELECT 1 FROM developer_app_event WHERE app_id = #{appId} "
            + "AND event_type = 'address.undeclared' AND JSON_VALUE(payload, '$.address') = #{address})")
    boolean undeclaredAddressSeen(@Param("appId") long appId, @Param("address") String address);

    /**
     * Due events of apps with an active webhook, shaped as deliveries so the dispatcher
     * sends them like any other. One app takes at most 20 rows of a batch. The grouping id
     * is the negated app id, so it cannot collide with a subscription id.
     */
    @Select(
            "SELECT x.* FROM (SELECT e.event_id AS deliveryId, -CAST(e.app_id AS SIGNED) AS subscriptionId, e.app_id AS appId, "
                    + "e.event_type AS appEvent, e.payload AS appPayload, e.attempts, w.target_url AS targetUrl, w.secret, "
                    + "ROW_NUMBER() OVER (PARTITION BY e.app_id ORDER BY e.next_attempt_at, e.event_id) AS subscriptionRank "
                    + "FROM developer_app_event e JOIN developer_app_webhook w ON w.app_id = e.app_id AND w.active = 1 "
                    + "WHERE e.delivery_status = 'PENDING' AND e.next_attempt_at <= CURRENT_TIMESTAMP(3)) x "
                    + "WHERE x.subscriptionRank <= 20 ORDER BY x.deliveryId LIMIT #{limit}")
    List<DueDelivery> findDue(int limit);

    @Update("UPDATE developer_app_event SET delivery_status = 'DELIVERED', attempts = attempts + 1, "
            + "http_status = #{httpStatus}, last_error = NULL WHERE event_id = #{id}")
    void markDelivered(@Param("id") long id, @Param("httpStatus") Integer httpStatus);

    @Update("UPDATE developer_app_event SET attempts = attempts + 1, http_status = #{httpStatus}, "
            + "last_error = #{error}, next_attempt_at = CURRENT_TIMESTAMP(3) + INTERVAL #{delaySeconds} SECOND "
            + "WHERE event_id = #{id}")
    void markRetry(
            @Param("id") long id,
            @Param("httpStatus") Integer httpStatus,
            @Param("error") String error,
            @Param("delaySeconds") long delaySeconds);

    @Update("UPDATE developer_app_event SET http_status = #{httpStatus}, last_error = #{error} WHERE event_id = #{id}")
    void markRateLimited(@Param("id") long id, @Param("httpStatus") Integer httpStatus, @Param("error") String error);

    @Update("UPDATE developer_app_event SET next_attempt_at = GREATEST(next_attempt_at, "
            + "CURRENT_TIMESTAMP(3) + INTERVAL #{delaySeconds} SECOND) "
            + "WHERE app_id = #{appId} AND delivery_status = 'PENDING'")
    void deferApp(@Param("appId") long appId, @Param("delaySeconds") long delaySeconds);

    @Update("UPDATE developer_app_event SET delivery_status = 'FAILED', attempts = attempts + 1, "
            + "http_status = #{httpStatus}, last_error = #{error} WHERE event_id = #{id}")
    void markFailed(@Param("id") long id, @Param("httpStatus") Integer httpStatus, @Param("error") String error);

    /** Drops what is still queued, when the webhook it was queued for is removed. */
    @Update("UPDATE developer_app_event SET delivery_status = 'NONE' WHERE app_id = #{appId} "
            + "AND delivery_status = 'PENDING'")
    void cancelPending(long appId);
}
