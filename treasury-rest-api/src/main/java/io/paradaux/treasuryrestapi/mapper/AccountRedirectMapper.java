package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.AccountRedirect;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * Writes to {@code account_redirects} (economy-flyway V2). Treasury reads the table to
 * route Vault calls; this API is its only writer at runtime.
 */
@Mapper
public interface AccountRedirectMapper {

    @Select("SELECT redirect_uuid_bin AS player_uuid, account_id, note "
            + "FROM account_redirects WHERE redirect_uuid_bin = #{playerUuid}")
    AccountRedirect find(@Param("playerUuid") UUID playerUuid);

    /** Locks the row so a change and its precondition check cannot interleave with another writer. */
    @Select("SELECT redirect_uuid_bin AS player_uuid, account_id, note "
            + "FROM account_redirects WHERE redirect_uuid_bin = #{playerUuid} FOR UPDATE")
    AccountRedirect findForUpdate(@Param("playerUuid") UUID playerUuid);

    @Insert("INSERT INTO account_redirects (redirect_uuid_bin, account_id, note) "
            + "VALUES (#{playerUuid}, #{accountId}, #{note})")
    int insert(@Param("playerUuid") UUID playerUuid, @Param("accountId") long accountId, @Param("note") String note);

    @Update("UPDATE account_redirects SET account_id = #{accountId}, note = #{note} "
            + "WHERE redirect_uuid_bin = #{playerUuid}")
    int update(@Param("playerUuid") UUID playerUuid, @Param("accountId") long accountId, @Param("note") String note);

    @Delete("DELETE FROM account_redirects WHERE redirect_uuid_bin = #{playerUuid}")
    int delete(@Param("playerUuid") UUID playerUuid);
}
