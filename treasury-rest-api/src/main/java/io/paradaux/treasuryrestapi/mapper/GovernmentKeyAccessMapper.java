package io.paradaux.treasuryrestapi.mapper;

import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Current-access lookups for API keys (ADT-269, ADT-296, ADT-307). A government key works
 * only while its owner can spend from the key's account; a personal key while its owner
 * holds the account; a business key while its owner is the firm's active proprietor.
 */
@Mapper
public interface GovernmentKeyAccessMapper {

    /** The owner and direct-row part of {@link #OWNER_CAN_SPEND}, opening the parenthesis. */
    String OWNER_OR_DIRECT = "(a.owner_uuid_bin = s.owner_uuid_bin "
            + "OR EXISTS (SELECT 1 FROM account_access x WHERE x.account_id = a.account_id "
            + "AND x.subject_uuid_bin = s.owner_uuid_bin AND x.removed_at IS NULL "
            + "AND x.level IN ('MEMBER','AUTHORIZER')) ";

    /** The group part of {@link #OWNER_CAN_SPEND}, left open for an extra row condition. */
    String GROUP_GRANT = "OR EXISTS (SELECT 1 FROM account_group_access g JOIN explorer_lp_group_member gm "
            + "ON gm.lp_group = g.lp_group WHERE g.account_id = a.account_id AND g.removed_at IS NULL "
            + "AND g.level IN ('MEMBER','AUTHORIZER') AND gm.player_uuid_bin = s.owner_uuid_bin ";

    /**
     * The spend-access rule for government and system accounts, written against the
     * alias {@code a} (the {@code accounts} row) and the alias {@code s} (a row with
     * {@code owner_uuid_bin}, the player being checked). Shared with the webhook
     * subscription tie so both read the same rule: the account owner, a direct
     * member or authorizer row, or a LuckPerms group (as synced into
     * {@code explorer_lp_group_member}) holding a member or authorizer grant.
     */
    String OWNER_CAN_SPEND = OWNER_OR_DIRECT + GROUP_GRANT + "))";

    /**
     * {@link #OWNER_CAN_SPEND} with group membership counted only from rows the sync
     * wrote in the last two hours, so a membership the sync stopped refreshing expires.
     */
    String OWNER_CAN_SPEND_FRESH_GROUPS =
            OWNER_OR_DIRECT + GROUP_GRANT + "AND gm.synced_at > CURRENT_TIMESTAMP - INTERVAL 2 HOUR))";

    /**
     * True when {@code ownerUuid} can spend from {@code accountId} by
     * {@link #OWNER_CAN_SPEND_FRESH_GROUPS}.
     */
    @Select("SELECT EXISTS (SELECT 1 FROM accounts a CROSS JOIN (SELECT #{ownerUuid} AS owner_uuid_bin) s "
            + "WHERE a.account_id = #{accountId} AND " + OWNER_CAN_SPEND_FRESH_GROUPS + ")")
    boolean ownerCanSpend(@Param("accountId") long accountId, @Param("ownerUuid") UUID ownerUuid);

    /**
     * True when {@code ownerUuid} owns {@code accountId} or holds a current direct member or
     * authorizer row on it (personal keys; no group grants are read).
     */
    @Select("SELECT EXISTS (SELECT 1 FROM accounts a CROSS JOIN (SELECT #{ownerUuid} AS owner_uuid_bin) s "
            + "WHERE a.account_id = #{accountId} AND " + OWNER_OR_DIRECT + "))")
    boolean ownerHoldsAccountDirectly(@Param("accountId") long accountId, @Param("ownerUuid") UUID ownerUuid);

    /** True when {@code ownerUuid} is the proprietor of {@code firmId} and the firm is not archived (business keys). */
    @Select("SELECT EXISTS (SELECT 1 FROM firm WHERE firm_id = #{firmId} AND is_archived = 0 "
            + "AND proprietor_uuid_bin = #{ownerUuid})")
    boolean ownerIsActiveProprietor(@Param("firmId") long firmId, @Param("ownerUuid") UUID ownerUuid);

    /**
     * True when the LuckPerms group sync has written a row in the last two hours; false
     * means the job is not running and group membership cannot be trusted.
     */
    @Select("SELECT EXISTS (SELECT 1 FROM explorer_lp_group_member "
            + "WHERE synced_at > CURRENT_TIMESTAMP - INTERVAL 2 HOUR)")
    boolean groupSyncFresh();

    /** True when the account grants member or authorizer access to at least one LuckPerms group. */
    @Select("SELECT EXISTS (SELECT 1 FROM account_group_access WHERE account_id = #{accountId} "
            + "AND removed_at IS NULL AND level IN ('MEMBER','AUTHORIZER'))")
    boolean accountHasGroupGrant(@Param("accountId") long accountId);
}
