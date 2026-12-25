package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.ApiKey;
import java.time.LocalDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ApiKeyMapper {

    @org.apache.ibatis.annotations.Insert("""
            INSERT INTO government_key_policy (key_id, last_used) VALUES (#{id}, UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE last_used = GREATEST(COALESCE(last_used, VALUES(last_used)), VALUES(last_used))
            """)
    void recordGovernmentUse(long id);

    /**
     * Single indexed lookup used by the verification pipeline (step 5–7).
     * key_id is the primary key so this is O(1).
     */
    String CURRENT_KEY = "SELECT key_id, key_type, owner_uuid_bin AS owner_uuid, account_id, firm_id, "
            + "       jwt_id, revoked, issued_at, expires_at "
            + "FROM api_keys k WHERE key_id = #{keyId} "
            + "AND (NOT EXISTS(SELECT 1 FROM feature_flags WHERE name='business.permissions.enabled' AND enabled=1) OR ("
            + "(key_type != 'BUSINESS' OR EXISTS (SELECT 1 FROM firm f WHERE f.firm_id=k.firm_id AND f.is_archived=0 AND f.proprietor_uuid_bin=k.owner_uuid_bin)) "
            + "AND (key_type != 'PERSONAL' OR k.account_id IS NULL OR EXISTS (SELECT 1 FROM accounts a WHERE a.account_id=k.account_id AND a.is_archived=0 AND a.owner_uuid_bin=k.owner_uuid_bin))))";

    @Select(CURRENT_KEY)
    ApiKey findByKeyId(@Param("keyId") long keyId);

    /**
     * Locking read used by the rotation service to re-confirm revocation status
     * before issuing a new token. Must be called within a transaction.
     */
    @Select(CURRENT_KEY + " FOR UPDATE")
    ApiKey findByKeyIdForUpdate(@Param("keyId") long keyId);

    /**
     * Atomically rotates the key. The UNIQUE constraint on jwt_id (uq_api_key_jwt_id)
     * prevents two concurrent rotations from both succeeding with the same jti.
     *
     * <p>The {@code WHERE revoked = 0} clause is the SQL-level guard that
     * "revoked stays revoked" — if a future code path bypasses the service-
     * level revocation re-check, the UPDATE is a silent no-op rather than
     * un-revoking the key. Returns the rows-affected count so callers can
     * detect that case and fail fast.
     */
    @Update("UPDATE api_keys " + "SET jwt_id = #{jwtId}, issued_at = #{issuedAt}, "
            + "    expires_at = #{expiresAt} "
            + "WHERE key_id = #{keyId} AND revoked = 0")
    int rotateKey(
            @Param("keyId") long keyId,
            @Param("jwtId") String jwtId,
            @Param("issuedAt") LocalDateTime issuedAt,
            @Param("expiresAt") LocalDateTime expiresAt);

    /** Revoke a key (ADT-14: replaces the explorer's direct UPDATE). Idempotent. */
    @Update("UPDATE api_keys SET revoked = 1 WHERE key_id = #{keyId}")
    int revoke(@Param("keyId") long keyId);

    /**
     * Marks the webhook subscriptions created with a key inactive, so a revoked key's
     * owner sees them stopped rather than active but silent (ADT-236). Delivery
     * already stops by itself once the key is revoked.
     */
    @Update("UPDATE webhook_subscription SET active = 0, disabled_at = NOW() "
            + "WHERE api_key_id = #{keyId} AND active = 1")
    int deactivateWebhooks(@Param("keyId") long keyId);
}
