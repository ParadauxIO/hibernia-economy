package io.paradaux.business.mappers;

import io.paradaux.business.internal.model.DisplacedFirm;
import io.paradaux.business.internal.model.Firm;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface FirmMapper {

    /**
     * Serializes creation for one proprietor until the surrounding transaction
     * commits or rolls back. The upsert also covers players with no firms yet;
     * locking existing firm rows alone would leave that case unprotected.
     */
    @Insert("""
            INSERT INTO firm_creation_lock (proprietor_uuid_bin)
            VALUES (uuid_to_bin(#{playerUuid}))
            ON DUPLICATE KEY UPDATE proprietor_uuid_bin = VALUES(proprietor_uuid_bin)
            """)
    void lockCreationForOwner(@Param("playerUuid") String playerUuid);

    @Insert("""
            INSERT INTO firm (display_name, proprietor_uuid_bin)
            VALUES (#{displayName}, uuid_to_bin(#{proprietorUuid}))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "firmId", keyColumn = "firm_id")
    void createFirm(Firm firm);

    /** Archived ownership is the durable refund destination; unchanged-owner metadata remains writable. */
    @Lang(org.apache.ibatis.scripting.xmltags.XMLLanguageDriver.class)
    @Update("""
            <script>
            UPDATE firm
            <set>
              <if test="displayName != null">display_name = #{displayName},</if>
              <if test="proprietorUuid != null">proprietor_uuid_bin = uuid_to_bin(#{proprietorUuid}),</if>
              <if test="discordUrl != null">discord_url = #{discordUrl},</if>
              <if test="hqRegion != null">hq_region = #{hqRegion},</if>
              <if test="defaultAccountId != null">default_account_id = #{defaultAccountId},</if>
              <if test="archived != null">is_archived = #{archived},</if>
              updated_at = CURRENT_TIMESTAMP
            </set>
            WHERE firm_id = #{firmId}
              <if test="proprietorUuid != null">
                AND (is_archived = 0 OR proprietor_uuid_bin = uuid_to_bin(#{proprietorUuid}))
              </if>
            </script>
            """)
    int updateFirm(Firm firm);

    /**
     * Archives a firm only if its proprietor still matches the refund snapshot,
     * and clears its default_account_id before the resumable account drain.
     * Subsequent ownership changes are forbidden, pinning every resumed refund
     * to this archived proprietor.
     *
     * <p>The {@code AND is_archived = 0} guard makes the transition atomic:
     * only the first caller to flip the flag sees a non-zero affected-row count,
     * so two concurrent disbands cannot both proceed to drain the same accounts.
     * Returns the number of rows updated (1 for the winner, 0 for a loser or an
     * already-archived firm).
     */
    @Update("""
            UPDATE firm
            SET is_archived = 1,
                default_account_id = NULL,
                updated_at = CURRENT_TIMESTAMP
            WHERE firm_id = #{firmId}
              AND is_archived = 0
              AND proprietor_uuid_bin = uuid_to_bin(#{expectedOwner})
            """)
    int archiveFirm(@Param("firmId") int firmId, @Param("expectedOwner") String expectedOwner);

    /** Revokes every BUSINESS API key of a firm that is being disbanded (ADT-234). */
    @Update("""
            UPDATE api_keys
               SET revoked = 1
             WHERE key_type = 'BUSINESS'
               AND firm_id = #{firmId}
               AND revoked = 0
            """)
    int revokeAllBusinessKeys(@Param("firmId") int firmId);

    /** Releases only an archived firm's reservation; active firms cannot be released. */
    @Update("""
            UPDATE firm
            SET name_released = 1, updated_at = CURRENT_TIMESTAMP
            WHERE firm_id = #{firmId} AND is_archived = 1 AND name_released = 0
            """)
    int releaseFirmName(@Param("firmId") int firmId);

    /** Lock the ownership snapshot until the handover transaction commits. */
    @Select("""
            SELECT firm_id AS firmId, bin_to_uuid(proprietor_uuid_bin) AS proprietorUuid,
                   is_archived AS archived
            FROM firm WHERE firm_id = #{firmId} FOR UPDATE
            """)
    Firm lockFirm(@Param("firmId") int firmId);

    @Select("""
            SELECT f.firm_id                     AS firmId,
                   f.display_name                AS displayName,
                   bin_to_uuid(f.proprietor_uuid_bin) AS proprietorUuid,
                   f.discord_url                 AS discordUrl,
                   f.hq_region                   AS hqRegion,
                   f.default_account_id          AS defaultAccountId,
                   f.is_archived                 AS archived,
                   f.created_at                  AS createdAt,
                   f.updated_at                  AS updatedAt
            FROM firm f
            WHERE f.proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
               OR EXISTS (
                    SELECT 1
                    FROM firm_employee e
                    WHERE e.firm_id = f.firm_id
                      AND e.player_uuid_bin = uuid_to_bin(#{playerUuid})
                      AND e.is_current = 1
               )
            ORDER BY f.firm_id DESC
            """)
    List<Firm> listOwnedOrMemberFirms(@Param("playerUuid") String playerUuid);

    @Select("""
            SELECT firm_id                              AS firmId,
                   display_name                         AS displayName,
                   bin_to_uuid(proprietor_uuid_bin)     AS proprietorUuid,
                   discord_url                          AS discordUrl,
                   hq_region                            AS hqRegion,
                   default_account_id                   AS defaultAccountId,
                   is_archived                          AS archived,
                   created_at                           AS createdAt,
                   updated_at                           AS updatedAt
            FROM firm
            WHERE (#{includeArchived} = TRUE OR is_archived = 0)
            ORDER BY firm_id DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<Firm> listAllFiltered(
            @Param("limit") int limit, @Param("offset") int offset, @Param("includeArchived") boolean includeArchived);

    @Select("""
            SELECT COUNT(*) > 0
            FROM firm
            WHERE display_name = #{firmName}
              AND is_archived = 0
              AND proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
            """)
    boolean isProprietorByFirmName(@Param("firmName") String firmName, @Param("playerUuid") String playerUuid);

    @Select("""
            SELECT COUNT(*) > 0
            FROM firm
            WHERE firm_id = #{firmId}
              AND proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
            """)
    boolean isProprietorByFirmId(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    @Select("""
            SELECT COUNT(*) > 0
            FROM firm
            WHERE firm_id = #{firmId}
              AND is_archived = 0
              AND proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
            """)
    boolean isActiveProprietorByFirmId(@Param("firmId") int firmId, @Param("playerUuid") String playerUuid);

    @Select("""
            SELECT COUNT(*)
            FROM firm
            WHERE proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
              AND is_archived = FALSE
            """)
    int getFirmsOwnedByCount(@Param("playerUuid") String playerUuid);

    @Select("""
            SELECT COUNT(1)
            FROM firm
            WHERE display_name = #{name}
              AND (is_archived = 0 OR name_released = 0)
            """)
    int getFirmsByNameCount(@Param("name") String name);

    /**
     * Seconds since this player most recently created a firm, or {@code null} if they
     * never have. Counts archived firms too (created_at survives a disband), so a
     * create/disband cycle can't bypass the creation cooldown. PAR-25.
     */
    @Select("""
            SELECT TIMESTAMPDIFF(SECOND, MAX(created_at), NOW())
            FROM firm
            WHERE proprietor_uuid_bin = uuid_to_bin(#{playerUuid})
            """)
    Long secondsSinceLastCreation(@Param("playerUuid") String playerUuid);

    @Select("""
              SELECT firm_id                         AS firmId,
                     display_name                    AS displayName,
                     bin_to_uuid(proprietor_uuid_bin) AS proprietorUuid,
                     discord_url                     AS discordUrl,
                     hq_region                       AS hqRegion,
                     default_account_id              AS defaultAccountId,
                     is_archived                     AS archived,
                     created_at                      AS createdAt,
                     updated_at                      AS updatedAt
                FROM firm
               WHERE firm_id = #{firmId}
               LIMIT 1
            """)
    Firm getFirmById(@Param("firmId") int firmId);

    /** {@link #getFirmById} for many firms in one round trip; unknown ids are absent (PAR-609). */
    @Select("""
            <script>
              SELECT firm_id                         AS firmId,
                     display_name                    AS displayName,
                     bin_to_uuid(proprietor_uuid_bin) AS proprietorUuid,
                     discord_url                     AS discordUrl,
                     hq_region                       AS hqRegion,
                     default_account_id              AS defaultAccountId,
                     is_archived                     AS archived,
                     created_at                      AS createdAt,
                     updated_at                      AS updatedAt
                FROM firm
               WHERE firm_id IN
               <foreach item='id' collection='ids' open='(' separator=',' close=')'>#{id}</foreach>
            </script>
            """)
    List<Firm> getFirmsByIds(@Param("ids") List<Integer> ids);

    @Select("""
              SELECT firm_id                         AS firmId,
                     display_name                    AS displayName,
                     bin_to_uuid(proprietor_uuid_bin) AS proprietorUuid,
                     discord_url                     AS discordUrl,
                     hq_region                       AS hqRegion,
                     default_account_id              AS defaultAccountId,
                     is_archived                     AS archived,
                     created_at                      AS createdAt,
                     updated_at                      AS updatedAt
                FROM firm
               WHERE display_name = #{name}
               ORDER BY is_archived ASC, name_released ASC, firm_id DESC
               LIMIT 1
            """)
    Firm getFirmByName(@Param("name") String name);

    @Select("""
            SELECT firm_id                              AS firmId,
                   display_name                         AS displayName,
                   bin_to_uuid(proprietor_uuid_bin)     AS proprietorUuid,
                   discord_url                          AS discordUrl,
                   hq_region                            AS hqRegion,
                   default_account_id                   AS defaultAccountId,
                   is_archived                          AS archived,
                   created_at                           AS createdAt,
                   updated_at                           AS updatedAt
            FROM firm
            WHERE is_archived = 0
            ORDER BY firm_id
            """)
    List<Firm> listAllActive();

    // ---- Name namespace (PAR-501) ----

    /**
     * Renames an active firm only if it still has the name the caller read. Two servers, or a
     * proprietor-side rename racing the sweep, cannot both act: the loser updates zero rows.
     * Deliberately skips the user-facing name validation; the caller only adds a fixed suffix.
     */
    @Update("""
            UPDATE firm
               SET display_name = #{newName}, updated_at = CURRENT_TIMESTAMP
             WHERE firm_id = #{firmId} AND is_archived = 0 AND display_name = #{expectedName}
            """)
    int renameFirmIfUnchanged(
            @Param("firmId") int firmId, @Param("expectedName") String expectedName, @Param("newName") String newName);

    /**
     * Firms that sit on a name a player has taken, to be renamed (active) or released (disbanded).
     * Only displacements logged inside the last 30 days and since enforcement was last switched on
     * count; clashes older than that are staff work. The firm must still reserve the name the
     * player holds now, so a firm already renamed, or a player who has moved on, drops out.
     */
    @Select("""
            SELECT DISTINCT f.firm_id                      AS firmId,
                            f.display_name                 AS displayName,
                            f.is_archived                  AS archived,
                            f.name_released                AS nameReleased,
                            bin_to_uuid(p.player_uuid_bin) AS playerUuid,
                            p.current_name                 AS playerName
              FROM name_claim_events e
              JOIN firm f ON f.firm_id = CAST(e.holder_ref AS UNSIGNED)
              JOIN economy_players p ON p.player_uuid_bin = UNHEX(e.claimant_ref)
             WHERE e.outcome = 'DISPLACED' AND e.holder_kind = 'FIRM' AND e.claimant_kind = 'PLAYER'
               AND e.created_at >= NOW() - INTERVAL 30 DAY
               AND e.created_at >= (SELECT DATE_FORMAT(MAX(updated_at), '%Y-%m-%d %H:%i:%s')
                                      FROM feature_flags WHERE name IN (#{claimsFlag}, #{namespaceFlag}))
               AND f.reserved_display_name = p.current_name
               AND p.current_name <> HEX(p.player_uuid_bin)
             ORDER BY f.firm_id
             LIMIT 50
            """)
    List<DisplacedFirm> listDisplacedFirms(
            @Param("claimsFlag") String claimsFlag, @Param("namespaceFlag") String namespaceFlag);

    /**
     * Active firms in the same window that have a different name now than the event recorded.
     * The sweep uses it to relabel corporate accounts after a rename whose relabel did not finish.
     */
    @Select("""
            SELECT DISTINCT f.firm_id AS firmId, f.display_name AS displayName, e.name_key AS eventName
              FROM name_claim_events e
              JOIN firm f ON f.firm_id = CAST(e.holder_ref AS UNSIGNED)
             WHERE e.outcome = 'DISPLACED' AND e.holder_kind = 'FIRM' AND e.claimant_kind = 'PLAYER'
               AND e.created_at >= NOW() - INTERVAL 30 DAY
               AND e.created_at >= (SELECT DATE_FORMAT(MAX(updated_at), '%Y-%m-%d %H:%i:%s')
                                      FROM feature_flags WHERE name IN (#{claimsFlag}, #{namespaceFlag}))
               AND f.is_archived = 0
               AND f.display_name <> e.name_key
               AND EXISTS (SELECT 1 FROM firm_accounts fa JOIN accounts a ON a.account_id = fa.account_id
                            WHERE fa.firm_id = f.firm_id AND fa.removed_at IS NULL
                              AND a.account_type = 'BUSINESS'
                              AND (a.display_name = CONCAT(e.name_key, ' Corporate Account')
                                   OR a.display_name = CONCAT(e.name_key, ' Corporate Account (', f.firm_id, ')')))
             ORDER BY f.firm_id, e.event_id
             LIMIT 50
            """)
    List<DisplacedFirm> listFirmsWithStaleAccountLabels(
            @Param("claimsFlag") String claimsFlag, @Param("namespaceFlag") String namespaceFlag);

    /**
     * What to tell a proprietor who has just joined: their active firms that a player displaced in
     * the last 7 days and whose name is not the one the event recorded. One row per firm, newest event.
     * The event records the name as the player spelled it when they took it, so that is the player's
     * name to show; the name the player has today may be a different one.
     */
    @Select("""
            SELECT f.firm_id AS firmId, f.display_name AS displayName, e.name_key AS eventName,
                   e.name_key AS playerName
              FROM name_claim_events e
              JOIN firm f ON f.firm_id = CAST(e.holder_ref AS UNSIGNED)
             WHERE e.outcome = 'DISPLACED' AND e.holder_kind = 'FIRM' AND e.claimant_kind = 'PLAYER'
               AND e.created_at >= NOW() - INTERVAL 7 DAY
               AND f.proprietor_uuid_bin = uuid_to_bin(#{proprietorUuid})
               AND f.is_archived = 0
               AND f.display_name <> e.name_key
               AND e.event_id = (SELECT MAX(e2.event_id) FROM name_claim_events e2
                                  WHERE e2.outcome = 'DISPLACED' AND e2.holder_kind = 'FIRM'
                                    AND e2.holder_ref = e.holder_ref
                                    AND e2.created_at >= NOW() - INTERVAL 7 DAY
                                    AND e2.name_key <> f.display_name)
             ORDER BY f.firm_id
             LIMIT 20
            """)
    List<DisplacedFirm> listRenamedForProprietor(@Param("proprietorUuid") String proprietorUuid);
}
