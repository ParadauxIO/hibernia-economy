package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.ApiKey;
import io.paradaux.treasuryrestapi.model.NewApiKey;
import java.time.LocalDateTime;
import java.util.UUID;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Writes behind a player's own key management (PAR-668). */
@Mapper
public interface DeveloperKeyMapper {

    @Select("SELECT EXISTS(SELECT 1 FROM explorer_identity WHERE player_uuid_bin = #{player})")
    boolean hasLinkedIdentity(@Param("player") UUID player);

    @Select("SELECT EXISTS(SELECT 1 FROM accounts WHERE account_id = #{accountId} AND account_type = 'PERSONAL' "
            + "AND is_archived = 0 AND owner_uuid_bin = #{player})")
    boolean ownsPersonalAccount(@Param("accountId") long accountId, @Param("player") UUID player);

    /**
     * The stored row, without the owner-relationship filter used to authenticate: a current
     * proprietor must be able to manage a key whose previous holder no longer can use it.
     */
    String KEY = "SELECT key_id, key_type, owner_uuid_bin AS owner_uuid, account_id, firm_id, jwt_id, revoked, "
            + "issued_at, expires_at FROM api_keys WHERE key_id = #{keyId}";

    @Select(KEY)
    ApiKey find(@Param("keyId") long keyId);

    @Select(KEY + " FOR UPDATE")
    ApiKey lock(@Param("keyId") long keyId);

    @Insert("INSERT INTO api_keys (key_type, account_id, firm_id, owner_uuid_bin, jwt_id, issued_at, expires_at) "
            + "VALUES (#{keyType}, #{accountId}, #{firmId}, #{owner}, #{jwtId}, #{issuedAt}, #{expiresAt})")
    @Options(useGeneratedKeys = true, keyProperty = "keyId", keyColumn = "key_id")
    void insert(NewApiKey key);

    @Update("UPDATE api_keys SET owner_uuid_bin = #{owner}, jwt_id = #{jwtId}, issued_at = #{issuedAt}, "
            + "expires_at = #{expiresAt} WHERE key_id = #{keyId} AND revoked = 0")
    int reissue(
            @Param("keyId") long keyId,
            @Param("owner") UUID owner,
            @Param("jwtId") String jwtId,
            @Param("issuedAt") LocalDateTime issuedAt,
            @Param("expiresAt") LocalDateTime expiresAt);

    @Update("UPDATE api_keys SET label = #{label} WHERE key_id = #{keyId}")
    void setLabel(@Param("keyId") long keyId, @Param("label") String label);
}
