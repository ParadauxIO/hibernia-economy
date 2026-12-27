package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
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
 * Personal and business keys work only while the owner still holds the relationship the
 * key was issued for: the account for a personal key, the active proprietorship of the
 * key's firm for a business key. Covers the mapper rules against the real schema and the
 * HTTP outcome behind {@code treasury.key_owner_relationship_check}.
 */
class KeyOwnerRelationshipIT extends EmbeddedDbIT {

    private static final String ME = "/api/v1/auth/me";
    private static final String FLAG = "treasury.key_owner_relationship_check";
    private static final int ACCOUNT = (int) TestTokens.PERSONAL_ACCOUNT;
    private static final int FIRM = (int) TestTokens.BUSINESS_FIRM;
    private static final UUID PERSONAL_OWNER = TestTokens.PERSONAL_OWNER;
    private static final UUID BUSINESS_OWNER = TestTokens.BUSINESS_OWNER;
    private static final UUID OTHER = UUID.fromString("7e570000-0000-0000-0000-0000000000bb");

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
        insertAccount(ACCOUNT, "PERSONAL", PERSONAL_OWNER, "Personal");
        exec("UPDATE api_keys SET account_id = ? WHERE key_id = ?", ps -> {
            ps.setInt(1, ACCOUNT);
            ps.setInt(2, TestTokens.PERSONAL_KEY);
        });
        org.mockito.Mockito.when(flags.isEnabled(FLAG)).thenReturn(true);
    }

    private void setAccountOwner(UUID owner) {
        exec("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(owner));
            ps.setInt(2, ACCOUNT);
        });
    }

    private void grantDirect(UUID subject, String level) {
        exec(
                "INSERT INTO account_access (account_id, subject_uuid_bin, level, added_by_uuid_bin) VALUES (?,?,?,?)",
                ps -> {
                    ps.setInt(1, ACCOUNT);
                    ps.setBytes(2, EmbeddedMariaDb.uuidBytes(subject));
                    ps.setString(3, level);
                    ps.setBytes(4, EmbeddedMariaDb.uuidBytes(OTHER));
                });
    }

    private void setProprietor(UUID owner) {
        exec("UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = ?", ps -> {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(owner));
            ps.setInt(2, FIRM);
        });
    }

    private void expectAccepted(String token) throws Exception {
        mvc.perform(get(ME).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
    }

    private void expectRefused(String token) throws Exception {
        mvc.perform(get(ME).header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("KEY_OWNER_NO_ACCESS"));
    }

    @Test
    void proprietorOfAnActiveFirmIsAccepted() throws Exception {
        assertThat(access.ownerIsActiveProprietor(FIRM, BUSINESS_OWNER)).isTrue();
        expectAccepted(tokens.business());
    }

    @Test
    void currentEmployeeWhoIsNotTheProprietorIsRefused() throws Exception {
        setProprietor(OTHER);
        insertFirmRole(9100, FIRM, "Manager", 1, false, false, false);
        insertEmployee(FIRM, BUSINESS_OWNER, 9100, false);
        assertThat(access.ownerIsActiveProprietor(FIRM, BUSINESS_OWNER)).isFalse();
        expectRefused(tokens.business());
    }

    @Test
    void removedEmployeeIsRefused() throws Exception {
        setProprietor(OTHER);
        insertFirmRole(9100, FIRM, "Manager", 1, false, false, false);
        insertEmployee(FIRM, BUSINESS_OWNER, 9100, true);
        expectRefused(tokens.business());
    }

    @Test
    void formerProprietorWithNoRowAtAllIsRefused() throws Exception {
        setProprietor(OTHER);
        expectRefused(tokens.business());
    }

    @Test
    void proprietorOfAnArchivedFirmIsRefused() throws Exception {
        archiveFirm(FIRM);
        assertThat(access.ownerIsActiveProprietor(FIRM, BUSINESS_OWNER)).isFalse();
        expectRefused(tokens.business());
    }

    @Test
    void businessKeyIsNotCheckedWhileTheFlagIsOff() throws Exception {
        org.mockito.Mockito.when(flags.isEnabled(FLAG)).thenReturn(false);
        setProprietor(OTHER);
        expectAccepted(tokens.business());
    }

    @Test
    void personalAccountOwnerIsAccepted() throws Exception {
        assertThat(access.ownerHoldsAccountDirectly(ACCOUNT, PERSONAL_OWNER)).isTrue();
        expectAccepted(tokens.personal());
    }

    @Test
    void personalOwnerWhoLostTheAccountIsRefused() throws Exception {
        setAccountOwner(OTHER);
        assertThat(access.ownerHoldsAccountDirectly(ACCOUNT, PERSONAL_OWNER)).isFalse();
        expectRefused(tokens.personal());
    }

    @Test
    void personalOwnerWithACurrentDirectMemberRowIsAccepted() throws Exception {
        setAccountOwner(OTHER);
        grantDirect(PERSONAL_OWNER, "MEMBER");
        expectAccepted(tokens.personal());
    }

    @Test
    void personalOwnerWhoseDirectRowWasRemovedIsRefused() throws Exception {
        setAccountOwner(OTHER);
        grantDirect(PERSONAL_OWNER, "AUTHORIZER");
        exec("UPDATE account_access SET removed_at = CURRENT_TIMESTAMP", ps -> {});
        expectRefused(tokens.personal());
    }

    @Test
    void personalKeyIsNotCheckedWhileTheFlagIsOff() throws Exception {
        org.mockito.Mockito.when(flags.isEnabled(FLAG)).thenReturn(false);
        setAccountOwner(OTHER);
        expectAccepted(tokens.personal());
    }
}
