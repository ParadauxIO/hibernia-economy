package io.paradaux.business.mappers;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.*;

public interface FirmRequestMapper {

    @Select("""
        SELECT DISTINCT CASE WHEN #{firm}='' THEN f.display_name ELSE p.current_name END AS choice
        FROM firm_transfer_requests t JOIN firm f ON f.firm_id=t.firm_id
        JOIN economy_players p ON p.player_uuid_bin=t.to_uuid_bin
        WHERE f.is_archived=0 AND t.expires_at>NOW() AND t.from_uuid_bin=f.proprietor_uuid_bin
          AND (#{firm}='' OR f.display_name=#{firm} OR CAST(f.firm_id AS CHAR)=#{firm})
          AND ((#{incoming} AND t.to_uuid_bin=uuid_to_bin(#{actor}))
            OR (NOT #{incoming} AND t.from_uuid_bin=uuid_to_bin(#{actor})))
          AND t.status=IF(#{confirmed},'CONFIRMED','PENDING')
        ORDER BY choice
        """)
    java.util.List<String> transfers(
            @Param("actor") String actor,
            @Param("firm") String firm,
            @Param("incoming") boolean incoming,
            @Param("confirmed") boolean confirmed);

    @Select("""
        SELECT DISTINCT p.current_name FROM firm_invites i JOIN economy_players p ON p.player_uuid_bin=i.player_uuid_bin
        WHERE i.firm_id=#{firmId} AND i.status='PENDING' AND i.expires_at>NOW()
        ORDER BY p.current_name
        """)
    java.util.List<String> outgoing(@Param("firmId") int firmId);

    @Select("""
        SELECT bin_to_uuid(player_uuid_bin) FROM firm_employee WHERE firm_id=#{id} AND is_current=1
        UNION SELECT bin_to_uuid(player_uuid_bin) FROM firm_invites
        WHERE firm_id=#{id} AND status='PENDING' AND expires_at>NOW()
        """)
    java.util.List<String> unavailable(@Param("id") int id);

    @Select("SELECT firm_id FROM firm WHERE is_archived=1 AND name_released=0 ORDER BY firm_id")
    java.util.List<Integer> releasable();

    // ======================== INVITES ========================

    @Select("""
            SELECT DISTINCT f.display_name
              FROM firm_invites i JOIN firm f ON f.firm_id = i.firm_id
             WHERE i.player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND i.status = 'PENDING' AND i.expires_at > NOW() AND f.is_archived = 0
             ORDER BY f.display_name
            """)
    java.util.List<String> pendingFirmNames(@Param("playerUuid") String playerUuid);

    @Insert("""
            INSERT INTO firm_invites (firm_id, player_uuid_bin, invited_by_uuid_bin, status, created_at, expires_at)
            VALUES (#{firmId}, uuid_to_bin(#{playerUuid}), uuid_to_bin(#{invitedBy}), 'PENDING', CURRENT_TIMESTAMP, #{expiresAt})
            """)
    int createInvite(
            @Param("firmId") int firmId,
            @Param("playerUuid") String playerUuid,
            @Param("invitedBy") String invitedBy,
            @Param("expiresAt") LocalDateTime expiresAt);

    @Select("""
        SELECT CASE WHEN EXISTS (
            SELECT 1 FROM firm_invites
             WHERE firm_id = #{firmId}
               AND player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND status = 'PENDING'
               AND expires_at > NOW()
             LIMIT 1
        ) THEN TRUE ELSE FALSE END
        """)
    Boolean hasPendingJobOffer(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    /**
     * Accept an invite iff it is PENDING and not expired.
     * Returns 1 if flipped to ACCEPTED, 0 otherwise.
     */
    @Update("""
            UPDATE firm_invites
               SET status = 'ACCEPTED'
             WHERE firm_id = #{firmId}
               AND player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND status = 'PENDING'
               AND expires_at > NOW()
            """)
    int acceptInvite(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    /**
     * Reject (now "DENY") an invite iff it is PENDING and not expired.
     * Returns 1 if flipped to DENIED, 0 otherwise.
     */
    @Update("""
            UPDATE firm_invites
               SET status = 'DENIED'
             WHERE firm_id = #{firmId}
               AND player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND status = 'PENDING'
               AND expires_at > NOW()
            """)
    int rejectInvite(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    @Update("""
                UPDATE firm_invites
                   SET status = 'DENIED'
                 WHERE firm_id = #{firmId}
                   AND player_uuid_bin = uuid_to_bin(#{playerUuid})
                   AND status = 'PENDING'
                   AND expires_at > NOW()
            """)
    int rescindInvite(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    /**
     * Expire this firm+player's invite if it is PENDING but past its expiry. Such a
     * row is invisible to {@link #hasPendingJobOffer} (which requires an unexpired
     * invite) yet still occupies the {@code uq_one_pending_invite} slot until the
     * periodic expiry job gets to it, so a re-offer must clear it first.
     */
    @Update("""
            UPDATE firm_invites
               SET status = 'EXPIRED'
             WHERE firm_id = #{firmId}
               AND player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND status = 'PENDING'
               AND expires_at <= NOW()
            """)
    int expireStaleInvite(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    /**
     * Expire any invites that are not yet ACCEPTED or DENIED
     * and whose expiry has passed.
     */
    @Update("""
            UPDATE firm_invites
               SET status = 'EXPIRED'
             WHERE status NOT IN ('ACCEPTED','DENIED','EXPIRED')
               AND expires_at <= NOW()
            """)
    int expireStaleInvites();

    @Select("""
            SELECT bin_to_uuid(invited_by_uuid_bin) AS invitedBy
              FROM firm_invites
             WHERE firm_id = #{firmId}
               AND player_uuid_bin = uuid_to_bin(#{playerUuid})
               AND status = 'ACCEPTED'
             ORDER BY created_at DESC
             LIMIT 1
            """)
    String getInviter(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    @Select("""
                SELECT bin_to_uuid(invited_by_uuid_bin) AS invitedBy
                  FROM firm_invites
                 WHERE firm_id = #{firmId}
                   AND player_uuid_bin = uuid_to_bin(#{playerUuid})
                   AND status = 'PENDING'
                   AND expires_at > NOW()
                 ORDER BY created_at DESC
                 LIMIT 1
                 FOR UPDATE
            """)
    String lockPendingInviter(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    // ==================== TRANSFER REQUESTS ====================

    /**
     * Create a transfer request:
     * from_uuid_bin is set to current proprietor of the firm.
     */
    @Insert("""
            INSERT INTO firm_transfer_requests (firm_id, from_uuid_bin, to_uuid_bin, token, status, created_at, expires_at)
            SELECT #{firmId},
                   f.proprietor_uuid_bin,
                   uuid_to_bin(#{toUuid}),
                   #{token},
                   'PENDING',
                   CURRENT_TIMESTAMP,
                   #{expiresAt}
              FROM firm f
             WHERE f.firm_id = #{firmId}
            """)
    int createTransferRequest(
            @Param("firmId") int firmId,
            @Param("toUuid") String toUuid,
            @Param("token") String token,
            @Param("expiresAt") LocalDateTime expiresAt);

    /**
     * Record a forced proprietor override ({@code /firm admin set proprietor}) as
     * a terminal {@code ADMIN_OVERRIDE} row, so a staff/DOC reassignment is
     * auditable in the same handover log as consent transfers (who, from whom, to
     * whom, when). {@code actorUuid} is the acting staff member; {@code token} is
     * an unused sentinel that satisfies the NOT NULL / UNIQUE column contract, and
     * {@code expires_at} is set to now (irrelevant for a completed override).
     */
    @Insert("""
            INSERT INTO firm_transfer_requests
                (firm_id, from_uuid_bin, to_uuid_bin, actor_uuid_bin, token, status, created_at, expires_at)
            VALUES (#{firmId},
                    uuid_to_bin(#{fromUuid}),
                    uuid_to_bin(#{toUuid}),
                    uuid_to_bin(#{actorUuid}),
                    #{token},
                    'ADMIN_OVERRIDE',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP)
            """)
    int recordAdminOverride(
            @Param("firmId") int firmId,
            @Param("fromUuid") String fromUuid,
            @Param("toUuid") String toUuid,
            @Param("actorUuid") String actorUuid,
            @Param("token") String token);

    /**
     * Expire this firm's in-flight transfer if it is past its expiry. Such a row can
     * no longer be confirmed, accepted or cancelled (all three require an unexpired
     * request) yet still occupies the {@code uq_one_active_transfer} slot until the
     * periodic expiry job gets to it, so a new transfer must clear it first.
     */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'EXPIRED'
             WHERE firm_id = #{firmId}
               AND status IN ('PENDING', 'CONFIRMED')
               AND expires_at <= NOW()
            """)
    int expireStaleTransfer(@Param("firmId") int firmId);

    /**
     * Cancel any in-flight (PENDING or CONFIRMED) proprietorship transfer for a firm.
     * Used by the admin proprietor override so a transfer the previous proprietor had
     * in flight can't later be completed and re-hand the firm to a third party. At
     * most one transfer is active per firm (the {@code uq_one_active_transfer}
     * constraint), so this touches at most one row. Returns the number cancelled.
     */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'CANCELLED'
             WHERE firm_id = #{firmId}
               AND status IN ('PENDING', 'CONFIRMED')
            """)
    int cancelActiveTransfers(@Param("firmId") int firmId);

    /**
     * Confirm a transfer iff token matches, it is PENDING, and not expired.
     * Returns 1 if flipped to CONFIRMED, 0 otherwise.
     */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'CONFIRMED'
             WHERE firm_id = #{firmId}
               AND to_uuid_bin = uuid_to_bin(#{toUuid})
               AND token = #{token}
               AND status = 'PENDING'
               AND expires_at > NOW()
            """)
    int confirmTransfer(@Param("firmId") int firmId, @Param("toUuid") String toUuid, @Param("token") String token);

    /**
     * Cancel the named, unexpired request before its owner confirms it.
     * Returns 1 if flipped to CANCELLED, 0 otherwise.
     */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'CANCELLED'
             WHERE firm_id = #{firmId}
               AND to_uuid_bin = uuid_to_bin(#{toUuid})
               AND status = 'PENDING'
               AND expires_at > NOW()
            """)
    int rejectTransfer(@Param("firmId") int firmId, @Param("toUuid") String toUuid);

    /** Only the recipient may decline a confirmed handover. Preserve pending declines. */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'CANCELLED'
             WHERE firm_id = #{firmId} AND to_uuid_bin = uuid_to_bin(#{actor})
               AND status IN ('PENDING','CONFIRMED') AND expires_at > NOW()
            """)
    int declineTransfer(@Param("firmId") int firmId, @Param("actor") String actor);

    /**
     * Accept a transfer iff it is CONFIRMED and not expired.
     * Returns 1 if flipped to ACCEPTED, 0 otherwise.
     */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'ACCEPTED'
             WHERE firm_id = #{firmId}
               AND to_uuid_bin = uuid_to_bin(#{toUuid})
               AND status = 'CONFIRMED'
               AND expires_at > NOW()
            """)
    int acceptTransfer(@Param("firmId") int firmId, @Param("toUuid") String toUuid);

    // House-keeping methods

    /**
     * Expire in-flight transfers whose expiry has passed. Only the two open states
     * (PENDING, CONFIRMED) can expire; every other status is terminal — notably
     * ADMIN_OVERRIDE, an audit row written with {@code expires_at = now} that a
     * "not in (terminal…)" predicate would rewrite to EXPIRED on the next run.
     */
    @Update("""
            UPDATE firm_transfer_requests
               SET status = 'EXPIRED'
             WHERE status IN ('PENDING','CONFIRMED')
               AND expires_at <= NOW()
            """)
    int expireStaleTransfers();
}
