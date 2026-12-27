package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.mapper.WebhookSubscriptionMapper;
import io.paradaux.treasuryrestapi.service.FeatureFlagService;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * A government key works only while its owner can spend from the key's account: the
 * account owner, a direct member or authorizer row, or a LuckPerms group grant as
 * synced into {@code explorer_lp_group_member}. Covers the mapper rule against the
 * real schema, the same rule as the webhook subscription tie, and the HTTP outcome
 * (including {@code /auth/rotate}).
 */
class GovernmentKeyAccessIT extends EmbeddedDbIT {

    private static final String ME = "/api/v1/auth/me";
    private static final String ROTATE = "/api/v1/auth/rotate";
    private static final int ACCOUNT = (int) TestTokens.GOVERNMENT_ACCOUNT;
    private static final UUID KEY_OWNER = TestTokens.GOVERNMENT_OWNER;
    private static final UUID ACCOUNT_OWNER = UUID.fromString("7e570000-0000-0000-0000-0000000000aa");
    private static final String GROUP = "treasury-dept";

    @Autowired
    private GovernmentKeyAccessMapper access;

    @Autowired
    private SecretKey signingKey;

    @MockitoBean
    private FeatureFlagService flags;

    private TestTokens tokens;

    @BeforeEach
    void seed() {
        tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        // The account belongs to someone else; the key owner holds only what a test grants.
        exec("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(ACCOUNT_OWNER));
            ps.setInt(2, ACCOUNT);
        });
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_api_keys"))
                .thenReturn(true);
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_key_access_check"))
                .thenReturn(true);
    }

    private void grantDirect(String level) {
        exec(
                "INSERT INTO account_access (account_id, subject_uuid_bin, level, added_by_uuid_bin) VALUES (?,?,?,?)",
                ps -> {
                    ps.setInt(1, ACCOUNT);
                    ps.setBytes(2, EmbeddedMariaDb.uuidBytes(KEY_OWNER));
                    ps.setString(3, level);
                    ps.setBytes(4, EmbeddedMariaDb.uuidBytes(ACCOUNT_OWNER));
                });
    }

    private void grantGroup(String level) {
        exec(
                "INSERT INTO account_group_access (account_id, lp_group, level, added_by_uuid_bin) VALUES (?,?,?,?)",
                ps -> {
                    ps.setInt(1, ACCOUNT);
                    ps.setString(2, GROUP);
                    ps.setString(3, level);
                    ps.setBytes(4, EmbeddedMariaDb.uuidBytes(ACCOUNT_OWNER));
                });
    }

    private void syncMember(UUID player, String syncedAtSql) {
        exec(
                "INSERT INTO explorer_lp_group_member (lp_group, player_uuid_bin, synced_at) VALUES (?,?," + syncedAtSql
                        + ")",
                ps -> {
                    ps.setString(1, GROUP);
                    ps.setBytes(2, EmbeddedMariaDb.uuidBytes(player));
                });
    }

    private boolean keyOwnerCanSpend() {
        return access.ownerCanSpend(ACCOUNT, KEY_OWNER);
    }

    /** Whether a webhook subscription by the key owner on the account is tied to it, by the webhook rule. */
    private boolean webhookTieHolds() {
        exec("DELETE FROM webhook_subscription", ps -> {});
        long sub = insertSubscription(
                KEY_OWNER, "GOVERNMENT", ACCOUNT, null, "https://127.0.0.1/hook", "s".repeat(64), true, 0);
        try (var c = dataSource.getConnection();
                var ps = c.prepareStatement("SELECT COUNT(*) FROM webhook_subscription s WHERE s.subscription_id = ? "
                        + "AND " + WebhookSubscriptionMapper.ACCOUNT_TIE)) {
            ps.setLong(1, sub);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1) == 1L;
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void ownerWithoutAnyGrantCannotSpend() {
        assertThat(keyOwnerCanSpend()).isFalse();
        assertThat(webhookTieHolds()).isFalse();
    }

    @Test
    void accountOwnerCanSpend() {
        exec("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(KEY_OWNER));
            ps.setInt(2, ACCOUNT);
        });
        assertThat(keyOwnerCanSpend()).isTrue();
        assertThat(webhookTieHolds()).isTrue();
    }

    @Test
    void directMemberAndDirectAuthorizerCanSpendButViewerCannot() {
        grantDirect("VIEWER");
        assertThat(keyOwnerCanSpend()).isFalse();
        assertThat(webhookTieHolds()).isFalse();
        exec("UPDATE account_access SET level = 'MEMBER'", ps -> {});
        assertThat(keyOwnerCanSpend()).isTrue();
        assertThat(webhookTieHolds()).isTrue();
        exec("UPDATE account_access SET level = 'AUTHORIZER'", ps -> {});
        assertThat(keyOwnerCanSpend()).isTrue();
    }

    @Test
    void removedDirectGrantDoesNotCount() {
        grantDirect("AUTHORIZER");
        exec("UPDATE account_access SET removed_at = CURRENT_TIMESTAMP", ps -> {});
        assertThat(keyOwnerCanSpend()).isFalse();
    }

    @Test
    void groupMemberAndGroupAuthorizerCanSpendButOnlyWhenTheyBelongToTheGroup() {
        grantGroup("MEMBER");
        assertThat(keyOwnerCanSpend()).isFalse();
        syncMember(KEY_OWNER, "CURRENT_TIMESTAMP");
        assertThat(keyOwnerCanSpend()).isTrue();
        assertThat(webhookTieHolds()).isTrue();
        exec("UPDATE account_group_access SET level = 'AUTHORIZER'", ps -> {});
        assertThat(keyOwnerCanSpend()).isTrue();
        exec("UPDATE account_group_access SET level = 'VIEWER'", ps -> {});
        assertThat(keyOwnerCanSpend()).isFalse();
        exec("UPDATE account_group_access SET level = 'MEMBER', removed_at = CURRENT_TIMESTAMP", ps -> {});
        assertThat(keyOwnerCanSpend()).isFalse();
    }

    @Test
    void groupMembershipTheSyncStoppedRefreshingDoesNotCount() {
        grantGroup("MEMBER");
        syncMember(KEY_OWNER, "CURRENT_TIMESTAMP - INTERVAL 3 HOUR");
        assertThat(keyOwnerCanSpend()).isFalse();
        // The webhook rule is unchanged: it does not bound the synced row's age.
        assertThat(webhookTieHolds()).isTrue();
    }

    @Test
    void accountHasGroupGrantCountsOnlyActiveMemberOrAuthorizerGrants() {
        assertThat(access.accountHasGroupGrant(ACCOUNT)).isFalse();
        grantGroup("VIEWER");
        assertThat(access.accountHasGroupGrant(ACCOUNT)).isFalse();
        exec("UPDATE account_group_access SET level = 'MEMBER'", ps -> {});
        assertThat(access.accountHasGroupGrant(ACCOUNT)).isTrue();
        exec("UPDATE account_group_access SET removed_at = CURRENT_TIMESTAMP", ps -> {});
        assertThat(access.accountHasGroupGrant(ACCOUNT)).isFalse();
    }

    @Test
    void groupSyncIsFreshOnlyForRowsWrittenInTheLastTwoHours() {
        assertThat(access.groupSyncFresh()).isFalse();
        syncMember(ACCOUNT_OWNER, "CURRENT_TIMESTAMP - INTERVAL 3 HOUR");
        assertThat(access.groupSyncFresh()).isFalse();
        syncMember(KEY_OWNER, "CURRENT_TIMESTAMP - INTERVAL 1 HOUR");
        assertThat(access.groupSyncFresh()).isTrue();
    }

    @Test
    void keyOwnerWithoutAccessIsRefusedOnEveryRouteAndNothingIsRotated() throws Exception {
        syncMember(ACCOUNT_OWNER, "CURRENT_TIMESTAMP");
        String token = tokens.government();
        String jtiBefore = jwtIdOf(TestTokens.GOVERNMENT_KEY);
        mvc.perform(get(ME).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("KEY_OWNER_NO_ACCESS"));
        mvc.perform(post(ROTATE).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("KEY_OWNER_NO_ACCESS"));
        assertThat(jwtIdOf(TestTokens.GOVERNMENT_KEY)).isEqualTo(jtiBefore);
    }

    @Test
    void keyOwnerWithAccessIsAcceptedAndMayRotate() throws Exception {
        syncMember(ACCOUNT_OWNER, "CURRENT_TIMESTAMP");
        grantDirect("MEMBER");
        mvc.perform(get(ME).header("Authorization", "Bearer " + tokens.government()))
                .andExpect(status().isOk());
        mvc.perform(post(ROTATE).header("Authorization", "Bearer " + tokens.government()))
                .andExpect(status().isOk());
    }

    @Test
    void staleGroupSyncDoesNotRefuseTheKeyWhenTheAccountGrantsAGroup() throws Exception {
        grantGroup("MEMBER");
        mvc.perform(get(ME).header("Authorization", "Bearer " + tokens.government()))
                .andExpect(status().isOk());
    }

    @Test
    void staleGroupSyncStillRefusesTheKeyWhenTheAccountGrantsNoGroup() throws Exception {
        mvc.perform(get(ME).header("Authorization", "Bearer " + tokens.government()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("KEY_OWNER_NO_ACCESS"));
    }

    @Test
    void checkIsSkippedWhileTheFlagIsOff() throws Exception {
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_key_access_check"))
                .thenReturn(false);
        syncMember(ACCOUNT_OWNER, "CURRENT_TIMESTAMP");
        mvc.perform(get(ME).header("Authorization", "Bearer " + tokens.government()))
                .andExpect(status().isOk());
    }
}
