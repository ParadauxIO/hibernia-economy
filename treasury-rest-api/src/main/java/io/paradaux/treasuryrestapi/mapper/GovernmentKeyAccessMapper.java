package io.paradaux.treasuryrestapi.mapper;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Current-access lookups for government API keys (ADT-269). A government key works
 * only while its owner can spend from the key's account.
 */
@Mapper
public interface GovernmentKeyAccessMapper {

    /**
     * The spend-access rule for government and system accounts, written against the
     * alias {@code a} (the {@code accounts} row) and the alias {@code s} (a row with
     * {@code owner_uuid_bin}, the player being checked). Shared with the webhook
     * subscription tie so both read the same rule: the account owner, a direct
     * member or authorizer row, or a LuckPerms group (as synced into
     * {@code explorer_lp_group_member}) holding a member or authorizer grant.
     */
    String OWNER_CAN_SPEND = "(a.owner_uuid_bin = s.owner_uuid_bin "
            + "OR EXISTS (SELECT 1 FROM account_access x WHERE x.account_id = a.account_id "
            + "AND x.subject_uuid_bin = s.owner_uuid_bin AND x.removed_at IS NULL "
            + "AND x.level IN ('MEMBER','AUTHORIZER')) "
            + "OR EXISTS (SELECT 1 FROM account_group_access g JOIN explorer_lp_group_member gm "
            + "ON gm.lp_group = g.lp_group WHERE g.account_id = a.account_id AND g.removed_at IS NULL "
            + "AND g.level IN ('MEMBER','AUTHORIZER') AND gm.player_uuid_bin = s.owner_uuid_bin))";

    /** True when {@code ownerUuid} can spend from {@code accountId} by {@link #OWNER_CAN_SPEND}. */
    @Select("SELECT EXISTS (SELECT 1 FROM accounts a CROSS JOIN (SELECT #{ownerUuid} AS owner_uuid_bin) s "
            + "WHERE a.account_id = #{accountId} AND " + OWNER_CAN_SPEND + ")")
    boolean ownerCanSpend(@Param("accountId") long accountId, @Param("ownerUuid") UUID ownerUuid);

    /**
     * True when the LuckPerms group sync has written a row in the last two hours; false
     * means the job is not running and group membership cannot be trusted.
     */
    @Select("SELECT EXISTS (SELECT 1 FROM explorer_lp_group_member "
            + "WHERE synced_at > CURRENT_TIMESTAMP - INTERVAL 2 HOUR)")
    boolean groupSyncFresh();
}
