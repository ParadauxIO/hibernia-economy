package io.paradaux.treasuryapi.mappers;

import io.paradaux.treasuryapi.model.economy.ApiKey;
import io.paradaux.treasuryapi.model.economy.KeyType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.*;

@Mapper
public interface ApiKeyMapper {

    // token is no longer persisted (ADT-6): the signed JWT is shown once at
    // issue/reissue and never stored or read back; only jwt_id (jti) is kept.
    @Insert("""
            INSERT INTO api_keys (key_type, account_id, firm_id, owner_uuid_bin, jwt_id, issued_at, expires_at)
            VALUES (#{keyType}, #{accountId}, #{firmId}, #{ownerUuid}, #{jwtId}, #{issuedAt}, #{expiresAt})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "keyId", keyColumn = "key_id")
    void insert(ApiKey apiKey);

    @Select("""
            SELECT key_id, key_type, account_id, firm_id, owner_uuid_bin,
                   jwt_id, issued_at, expires_at, revoked
              FROM api_keys
             WHERE key_id = #{keyId}
            """)
    @Results(
            id = "apiKeyMap",
            value = {
                @Result(column = "key_id", property = "keyId", id = true),
                @Result(column = "key_type", property = "keyType"),
                @Result(column = "account_id", property = "accountId"),
                @Result(column = "firm_id", property = "firmId"),
                @Result(column = "owner_uuid_bin", property = "ownerUuid"),
                @Result(column = "jwt_id", property = "jwtId"),
                @Result(column = "issued_at", property = "issuedAt", javaType = Instant.class),
                @Result(column = "expires_at", property = "expiresAt", javaType = Instant.class),
                @Result(column = "revoked", property = "revoked")
            })
    ApiKey findById(@Param("keyId") int keyId);

    // `AND revoked = 0` is the SQL-level guard that "revoked stays revoked": a
    // revoked key must not be resurrected by reissuing it (ADT-110). The 0-rows
    // result is treated as a terminal-state rejection by the service. Mirrors the
    // treasury-rest-api ApiKeyMapper.rotateKey guard so both writers to api_keys
    // agree on the revoke invariant.
    //
    // owner_uuid_bin is rewritten with the reissuing player so the row always names
    // the same identity as the freshly minted JWT's subject (a BUSINESS key may be
    // reissued by a proprietor other than its original issuer).
    @Update("""
            UPDATE api_keys
               SET owner_uuid_bin = #{ownerUuid},
                   jwt_id         = #{jwtId},
                   issued_at      = #{issuedAt},
                   expires_at     = #{expiresAt}
             WHERE key_id = #{keyId}
               AND revoked = 0
            """)
    int reissue(
            @Param("keyId") int keyId,
            @Param("ownerUuid") UUID ownerUuid,
            @Param("jwtId") String jwtId,
            @Param("issuedAt") Instant issuedAt,
            @Param("expiresAt") Instant expiresAt);

    @Update("UPDATE api_keys SET revoked = 1 WHERE key_id = #{keyId}")
    int revoke(@Param("keyId") int keyId);

    // ---- Typed list queries (owned by the caller) ----

    @Select("""
            SELECT key_id, key_type, account_id, firm_id, owner_uuid_bin,
                   jwt_id, issued_at, expires_at, revoked
              FROM api_keys
             WHERE key_type = #{keyType}
               AND owner_uuid_bin = #{ownerUuid}
             ORDER BY key_id
            """)
    @ResultMap("apiKeyMap")
    List<ApiKey> findByOwnerAndType(@Param("ownerUuid") UUID ownerUuid, @Param("keyType") KeyType keyType);

    // ---- Government keys of one account ----

    @Select("""
            SELECT key_id, key_type, account_id, firm_id, owner_uuid_bin,
                   jwt_id, issued_at, expires_at, revoked
              FROM api_keys
             WHERE key_type = 'GOVERNMENT'
               AND account_id = #{accountId}
             ORDER BY key_id
            """)
    @ResultMap("apiKeyMap")
    List<ApiKey> findGovernmentByAccount(@Param("accountId") int accountId);

    // ---- Accounts that have government keys (few rows: one per government account with a key) ----

    @Select("SELECT DISTINCT account_id FROM api_keys WHERE key_type = 'GOVERNMENT' AND account_id IS NOT NULL")
    List<Integer> findAccountsWithGovernmentKeys();

    // ---- Business keys of the firms the player currently owns (ADT-234) ----

    @Select("""
            SELECT ak.key_id, ak.key_type, ak.account_id, ak.firm_id, ak.owner_uuid_bin,
                   ak.jwt_id, ak.issued_at, ak.expires_at, ak.revoked
              FROM api_keys ak
             WHERE ak.key_type = 'BUSINESS'
               AND (ak.owner_uuid_bin = #{playerUuid}
                    OR (ak.revoked = 0
                        AND ak.firm_id IN (SELECT f.firm_id FROM firm f
                                            WHERE f.proprietor_uuid_bin = #{playerUuid})))
             ORDER BY ak.key_id
            """)
    @ResultMap("apiKeyMap")
    List<ApiKey> findBusinessForProprietor(@Param("playerUuid") UUID playerUuid);

    // ---- Business access — keys for firms the player is employed at ----

    @Select("""
            SELECT DISTINCT ak.key_id, ak.key_type, ak.account_id, ak.firm_id, ak.owner_uuid_bin,
                   ak.jwt_id, ak.issued_at, ak.expires_at, ak.revoked
              FROM api_keys ak
              JOIN firm_employee fe ON ak.firm_id = fe.firm_id
             WHERE ak.key_type = 'BUSINESS'
               AND fe.player_uuid_bin = #{playerUuid}
               AND fe.is_current = 1
             ORDER BY ak.key_id
            """)
    @ResultMap("apiKeyMap")
    List<ApiKey> findBusinessAccessibleByEmployee(@Param("playerUuid") UUID playerUuid);
}
