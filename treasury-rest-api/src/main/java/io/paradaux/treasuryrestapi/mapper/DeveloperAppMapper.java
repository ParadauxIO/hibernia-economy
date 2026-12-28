package io.paradaux.treasuryrestapi.mapper;

import io.paradaux.treasuryrestapi.model.apps.AppAddress;
import io.paradaux.treasuryrestapi.model.apps.AppCredential;
import io.paradaux.treasuryrestapi.model.apps.AppLink;
import io.paradaux.treasuryrestapi.model.apps.AppVersion;
import io.paradaux.treasuryrestapi.model.apps.AppWebhook;
import io.paradaux.treasuryrestapi.model.apps.DeveloperApp;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Apps, their versions, credentials, addresses, domains, customer links and webhook (V79). */
@Mapper
public interface DeveloperAppMapper {

    String APP_COLUMNS = "SELECT app_id, public_id, owner_firm_id, responsible_uuid_bin AS responsible_uuid, "
            + "status, status_reason, live_version_id, address_exempt_reason FROM developer_app ";

    // ── apps ────────────────────────────────────────────────────────────────

    @Select(APP_COLUMNS + "WHERE app_id = #{appId}")
    DeveloperApp findById(long appId);

    @Select(APP_COLUMNS + "WHERE public_id = #{publicId}")
    DeveloperApp findByPublicId(String publicId);

    @Select(APP_COLUMNS + "WHERE app_id = #{appId} FOR UPDATE")
    DeveloperApp lockById(long appId);

    @Options(useGeneratedKeys = true, keyProperty = "appId", keyColumn = "app_id")
    @Insert("INSERT INTO developer_app (public_id, owner_firm_id, responsible_uuid_bin) "
            + "VALUES (#{publicId}, #{ownerFirmId}, #{responsibleUuid})")
    void insert(DeveloperApp app);

    @Update("UPDATE developer_app SET status = #{status}, status_reason = #{reason} WHERE app_id = #{appId}")
    void updateStatus(@Param("appId") long appId, @Param("status") String status, @Param("reason") String reason);

    @Update("UPDATE developer_app SET live_version_id = #{versionId} WHERE app_id = #{appId}")
    void setLiveVersion(@Param("appId") long appId, @Param("versionId") long versionId);

    @Update("UPDATE developer_app SET address_exempt_reason = #{reason}, address_exempt_by = #{by}, "
            + "address_exempt_at = IF(#{reason} IS NULL, NULL, CURRENT_TIMESTAMP(3)) WHERE app_id = #{appId}")
    void setExemption(@Param("appId") long appId, @Param("reason") String reason, @Param("by") UUID by);

    // ── identity ────────────────────────────────────────────────────────────

    @Select("SELECT EXISTS (SELECT 1 FROM explorer_identity WHERE player_uuid_bin = #{player})")
    boolean hasIdentity(@Param("player") UUID player);

    /** Locks the player's identity row. */
    @Select("SELECT 1 FROM explorer_identity WHERE player_uuid_bin = #{player} FOR UPDATE")
    List<Integer> lockIdentity(@Param("player") UUID player);

    @Select("SELECT COUNT(*) FROM developer_app WHERE responsible_uuid_bin = #{player} AND status <> 'DELETED'")
    int countApps(@Param("player") UUID player);

    // ── versions and terms ──────────────────────────────────────────────────

    String VERSION_COLUMNS = "SELECT version_id, app_id, state, name, description, permissions, permission_reason, "
            + "return_url, website_url, discord_url, source_url, support_contact, discord_handle, backup_contact, "
            + "hosting_provider FROM developer_app_version ";

    @Select(VERSION_COLUMNS + "WHERE version_id = #{versionId}")
    AppVersion findVersion(long versionId);

    @Select(VERSION_COLUMNS + "WHERE app_id = #{appId} ORDER BY version_id DESC LIMIT 1")
    AppVersion findNewestVersion(long appId);

    @Options(useGeneratedKeys = true, keyProperty = "versionId", keyColumn = "version_id")
    @Insert("INSERT INTO developer_app_version (app_id, name, description, permissions, permission_reason, "
            + "return_url, website_url, discord_url, source_url, support_contact, discord_handle, backup_contact, "
            + "hosting_provider) VALUES (#{appId}, #{name}, #{description}, #{permissions}, #{permissionReason}, "
            + "#{returnUrl}, #{websiteUrl}, #{discordUrl}, #{sourceUrl}, #{supportContact}, #{discordHandle}, "
            + "#{backupContact}, #{hostingProvider})")
    void insertVersion(AppVersion version);

    @Update("UPDATE developer_app_version SET state = 'DRAFT', name = #{name}, description = #{description}, "
            + "permissions = #{permissions}, permission_reason = #{permissionReason}, return_url = #{returnUrl}, "
            + "website_url = #{websiteUrl}, discord_url = #{discordUrl}, source_url = #{sourceUrl}, "
            + "support_contact = #{supportContact}, discord_handle = #{discordHandle}, "
            + "backup_contact = #{backupContact}, hosting_provider = #{hostingProvider} "
            + "WHERE version_id = #{versionId}")
    void updateDraft(AppVersion version);

    @Update("UPDATE developer_app_version SET state = 'SUBMITTED', terms_version = #{terms}, "
            + "submitted_at = CURRENT_TIMESTAMP(3), reviewed_by = NULL, reviewed_at = NULL "
            + "WHERE version_id = #{versionId}")
    void submit(@Param("versionId") long versionId, @Param("terms") int terms);

    @Update("UPDATE developer_app_version SET state = #{state}, reviewed_by = #{reviewer}, "
            + "reviewed_at = CURRENT_TIMESTAMP(3), review_note = #{note} WHERE version_id = #{versionId}")
    void review(
            @Param("versionId") long versionId,
            @Param("state") String state,
            @Param("reviewer") UUID reviewer,
            @Param("note") String note);

    @Update("UPDATE developer_app_version SET state = 'SUPERSEDED' WHERE version_id = #{versionId}")
    void supersede(long versionId);

    @Insert("INSERT INTO developer_terms_acceptance (player_uuid_bin, app_id, terms_version, source_ip) "
            + "VALUES (#{player}, #{appId}, #{terms}, #{ip})")
    void acceptTerms(
            @Param("player") UUID player,
            @Param("appId") long appId,
            @Param("terms") int terms,
            @Param("ip") String ip);

    // ── credentials ─────────────────────────────────────────────────────────

    @Select("SELECT c.credential_id, c.app_id, c.secret_hash, c.revoked_at IS NOT NULL AS revoked, "
            + "a.status AS app_status FROM developer_app_credential c JOIN developer_app a ON a.app_id = c.app_id "
            + "WHERE c.credential_id = #{credentialId}")
    AppCredential findCredential(long credentialId);

    @Select("SELECT COUNT(*) FROM developer_app_credential WHERE app_id = #{appId} AND revoked_at IS NULL")
    int countLiveCredentials(long appId);

    @Insert("INSERT INTO developer_app_credential (app_id, secret_hash, created_by) "
            + "VALUES (#{appId}, #{hash}, #{by})")
    @Options(useGeneratedKeys = true, keyProperty = "holder.credentialId", keyColumn = "credential_id")
    void insertCredential(
            @Param("holder") AppCredential holder,
            @Param("appId") long appId,
            @Param("hash") byte[] hash,
            @Param("by") UUID by);

    @Update("UPDATE developer_app_credential SET revoked_at = CURRENT_TIMESTAMP(3) "
            + "WHERE credential_id = #{credentialId} AND app_id = #{appId} AND revoked_at IS NULL")
    int revokeCredential(@Param("appId") long appId, @Param("credentialId") long credentialId);

    @Update("UPDATE developer_app_credential SET revoked_at = CURRENT_TIMESTAMP(3) "
            + "WHERE app_id = #{appId} AND revoked_at IS NULL")
    void revokeAllCredentials(long appId);

    // ── addresses ───────────────────────────────────────────────────────────

    @Select("SELECT address_id, app_id, cidr FROM developer_app_address "
            + "WHERE app_id = #{appId} AND removed_at IS NULL ORDER BY address_id")
    List<AppAddress> liveAddresses(long appId);

    @Insert("INSERT INTO developer_app_address (app_id, cidr, label, added_by) "
            + "VALUES (#{appId}, #{cidr}, #{label}, #{by})")
    @Options(useGeneratedKeys = true, keyProperty = "holder.addressId", keyColumn = "address_id")
    void insertAddress(
            @Param("holder") AppAddress holder,
            @Param("appId") long appId,
            @Param("cidr") String cidr,
            @Param("label") String label,
            @Param("by") UUID by);

    @Update("UPDATE developer_app_address SET removed_at = CURRENT_TIMESTAMP(3), removed_by = #{by} "
            + "WHERE address_id = #{addressId} AND app_id = #{appId} AND removed_at IS NULL")
    int removeAddress(@Param("appId") long appId, @Param("addressId") long addressId, @Param("by") UUID by);

    // ── domains ─────────────────────────────────────────────────────────────

    @Select("SELECT code FROM developer_app_domain WHERE app_id = #{appId} AND host = #{host}")
    String findDomainCode(@Param("appId") long appId, @Param("host") String host);

    @Select("SELECT COUNT(*) FROM developer_app_domain WHERE app_id = #{appId}")
    int countDomains(long appId);

    @Insert("INSERT INTO developer_app_domain (app_id, host, code) VALUES (#{appId}, #{host}, #{code})")
    void insertDomain(@Param("appId") long appId, @Param("host") String host, @Param("code") String code);

    @Update("UPDATE developer_app_domain SET verified_at = CURRENT_TIMESTAMP(3) "
            + "WHERE app_id = #{appId} AND host = #{host}")
    void markDomainVerified(@Param("appId") long appId, @Param("host") String host);

    // ── customer links ──────────────────────────────────────────────────────

    @Insert("INSERT INTO developer_app_link (app_id, token_hash, customer_ref, expires_at) "
            + "VALUES (#{appId}, #{hash}, #{customerRef}, UTC_TIMESTAMP(3) + INTERVAL #{minutes} MINUTE)")
    void insertLink(
            @Param("appId") long appId,
            @Param("hash") byte[] hash,
            @Param("customerRef") String customerRef,
            @Param("minutes") int minutes);

    @Select("SELECT link_id, app_id, customer_ref FROM developer_app_link WHERE token_hash = #{hash} "
            + "AND app_id = #{appId}")
    AppLink findLink(@Param("appId") long appId, @Param("hash") byte[] hash);

    /** Consumes an unused, unexpired link. 0 when another request got there first. */
    @Update("UPDATE developer_app_link SET used_at = UTC_TIMESTAMP(3) "
            + "WHERE link_id = #{linkId} AND used_at IS NULL AND expires_at > UTC_TIMESTAMP(3)")
    int useLink(long linkId);

    // ── webhook ─────────────────────────────────────────────────────────────

    @Select("SELECT app_id, target_url, secret, active FROM developer_app_webhook WHERE app_id = #{appId}")
    AppWebhook findWebhook(long appId);

    @Insert("INSERT INTO developer_app_webhook (app_id, target_url, secret, active) "
            + "VALUES (#{appId}, #{targetUrl}, #{secret}, #{active})")
    void insertWebhook(AppWebhook webhook);

    @Update("UPDATE developer_app_webhook SET target_url = #{targetUrl}, active = #{active}, "
            + "consecutive_failures = IF(#{active}, 0, consecutive_failures), "
            + "disabled_at = IF(#{active}, NULL, disabled_at) WHERE app_id = #{appId}")
    void updateWebhook(
            @Param("appId") long appId, @Param("targetUrl") String targetUrl, @Param("active") boolean active);

    @Update("UPDATE developer_app_webhook SET secret = #{secret} WHERE app_id = #{appId}")
    void updateWebhookSecret(@Param("appId") long appId, @Param("secret") String secret);

    @Delete("DELETE FROM developer_app_webhook WHERE app_id = #{appId}")
    void deleteWebhook(long appId);

    @Update("UPDATE developer_app_webhook SET consecutive_failures = 0 WHERE app_id = #{appId}")
    void resetWebhookFailures(long appId);

    @Update("UPDATE developer_app_webhook SET consecutive_failures = consecutive_failures + 1 "
            + "WHERE app_id = #{appId}")
    void incrementWebhookFailures(long appId);

    @Update("UPDATE developer_app_webhook SET active = 0, disabled_at = CURRENT_TIMESTAMP(3) "
            + "WHERE app_id = #{appId} AND active = 1 AND consecutive_failures >= #{threshold}")
    int disableWebhookIfOverThreshold(@Param("appId") long appId, @Param("threshold") long threshold);
}
