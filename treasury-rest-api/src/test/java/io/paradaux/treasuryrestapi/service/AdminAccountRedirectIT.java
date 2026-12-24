package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.paradaux.treasuryrestapi.dto.AccountRedirectChangeResponse;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.model.AccountRedirect;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * The admin single-writer for {@code account_redirects}, against real MariaDB with the
 * production schema. A redirect decides which wallet a player's Vault calls spend
 * from, so each test asserts the stored row as well as the answer.
 */
class AdminAccountRedirectIT extends EmbeddedDbIT {

    private static final UUID ADMIN = UUID.fromString("99999999-9999-9999-9999-999999999999");
    private static final UUID LEGACY = UUID.fromString("a3521f89-b5d0-4860-a0a0-5467f82e3233");
    private static final UUID OTHER = UUID.fromString("234f99e3-4449-49e3-9b8a-ce9a48bd2307");
    private static final int GOV = 100;
    private static final int GOV_B = 101;
    private static final int GOV_ARCHIVED = 102;
    private static final int PERSONAL = 200;
    private static final int BUSINESS = 201;

    @Autowired
    private AdminAccountRedirectService redirects;

    @Autowired
    private SecretKey signingKey;

    @BeforeEach
    void seedAccounts() {
        insertAccount(GOV, "GOVERNMENT", null, "DCGovernmentOR");
        insertAccount(GOV_B, "GOVERNMENT", null, "DCGovernmentAV");
        insertAccount(GOV_ARCHIVED, "GOVERNMENT", null, "GovRetired");
        exec("UPDATE accounts SET is_archived = 1 WHERE account_id = ?", ps -> ps.setInt(1, GOV_ARCHIVED));
        insertAccount(PERSONAL, "PERSONAL", LEGACY, "DCGovernmentOR");
        insertAccount(BUSINESS, "BUSINESS", null, "Acme");
    }

    private VerifiedToken service() {
        return new VerifiedToken(1L, ADMIN, "SERVICE", null, null);
    }

    private VerifiedToken personal() {
        return new VerifiedToken(2L, ADMIN, "PERSONAL", 1L, null);
    }

    /** The stored redirect for a player as "accountId|note", or null when there is none. */
    private String stored(UUID player) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "SELECT account_id, note FROM account_redirects WHERE redirect_uuid_bin = ?")) {
            ps.setBytes(1, EmbeddedMariaDb.uuidBytes(player));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) + "|" + rs.getString(2) : null;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private ApiException refused(Runnable call) {
        ApiException ex = catchThrowableOfType(ApiException.class, call::run);
        assertThat(ex).as("the call should have been refused").isNotNull();
        return ex;
    }

    // ── create ─────────────────────────────────────────────────────────────────────

    @Test
    void create_storesTheRedirectAndReportsNoPreviousValue() {
        AccountRedirectChangeResponse change = redirects.save(service(), LEGACY, GOV, "  legacy Oregon ledger  ", null);

        assertThat(stored(LEGACY)).isEqualTo(GOV + "|legacy Oregon ledger");
        assertThat(change.previous()).isNull();
        assertThat(change.current()).isEqualTo(new AccountRedirect(LEGACY, GOV, "legacy Oregon ledger"));
    }

    @Test
    void create_storesABlankNoteAsNull() {
        redirects.save(service(), LEGACY, GOV, "   ", null);
        assertThat(stored(LEGACY)).isEqualTo(GOV + "|null");
    }

    @Test
    void create_requiresServiceKey() {
        ApiException ex = refused(() -> redirects.save(personal(), LEGACY, GOV, null, null));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rowCount("account_redirects")).isZero();
    }

    @Test
    void create_refusesTargetsThatAreNotActiveGovernmentAccounts() {
        for (int target : new int[] {PERSONAL, BUSINESS, GOV_ARCHIVED}) {
            ApiException ex = refused(() -> redirects.save(service(), LEGACY, target, null, null));
            assertThat(ex.getStatus()).as("target %d", target).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(ex.getErrorCode()).as("target %d", target).isEqualTo("INVALID_REDIRECT_TARGET");
        }
        ApiException missing = refused(() -> redirects.save(service(), LEGACY, 999_999, null, null));
        assertThat(missing.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getErrorCode()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(rowCount("account_redirects")).isZero();
    }

    @Test
    void create_refusesToOverwriteAnExistingRedirect() {
        redirects.save(service(), LEGACY, GOV, "first", null);

        ApiException ex = refused(() -> redirects.save(service(), LEGACY, GOV_B, "second", null));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("REDIRECT_EXISTS");
        assertThat(stored(LEGACY)).isEqualTo(GOV + "|first");
    }

    @Test
    void create_refusesTheNilUuidAndOverlongNotes() {
        ApiException nil = refused(() -> redirects.save(service(), new UUID(0L, 0L), GOV, null, null));
        assertThat(nil.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(nil.getErrorCode()).isEqualTo("INVALID_PARAM");

        ApiException note = refused(() -> redirects.save(service(), LEGACY, GOV, "n".repeat(256), null));
        assertThat(note.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(note.getErrorCode()).isEqualTo("INVALID_BODY");

        redirects.save(service(), LEGACY, GOV, "n".repeat(255), null);
        assertThat(stored(LEGACY)).isEqualTo(GOV + "|" + "n".repeat(255));
    }

    // ── change ─────────────────────────────────────────────────────────────────────

    @Test
    void change_retargetsWhenTheCallerSawTheCurrentTarget() {
        redirects.save(service(), LEGACY, GOV, "first", null);

        AccountRedirectChangeResponse change = redirects.save(service(), LEGACY, GOV_B, "moved", (long) GOV);

        assertThat(stored(LEGACY)).isEqualTo(GOV_B + "|moved");
        assertThat(change.previous()).isEqualTo(new AccountRedirect(LEGACY, GOV, "first"));
        assertThat(change.current()).isEqualTo(new AccountRedirect(LEGACY, GOV_B, "moved"));
        assertThat(rowCount("account_redirects")).isEqualTo(1);
    }

    @Test
    void change_refusesAStaleTargetAndLeavesTheStoredRedirect() {
        redirects.save(service(), LEGACY, GOV, "first", null);
        redirects.save(service(), LEGACY, GOV_B, "moved by someone else", (long) GOV);

        ApiException ex = refused(() -> redirects.save(service(), LEGACY, GOV, "stale form", (long) GOV));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getErrorCode()).isEqualTo("REDIRECT_CHANGED");
        assertThat(stored(LEGACY)).isEqualTo(GOV_B + "|moved by someone else");
    }

    @Test
    void change_refusesWhenTheRedirectWasRemoved() {
        ApiException ex = refused(() -> redirects.save(service(), LEGACY, GOV_B, null, (long) GOV));

        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("REDIRECT_NOT_FOUND");
        assertThat(rowCount("account_redirects")).isZero();
    }

    @Test
    void change_validatesANewTargetButAllowsANoteEditOnAnArchivedOne() {
        redirects.save(service(), LEGACY, GOV, "first", null);
        ApiException ex = refused(() -> redirects.save(service(), LEGACY, PERSONAL, "first", (long) GOV));
        assertThat(ex.getErrorCode()).isEqualTo("INVALID_REDIRECT_TARGET");
        assertThat(stored(LEGACY)).isEqualTo(GOV + "|first");

        exec("UPDATE accounts SET is_archived = 1 WHERE account_id = ?", ps -> ps.setInt(1, GOV));
        redirects.save(service(), LEGACY, GOV, "archived on purpose", (long) GOV);
        assertThat(stored(LEGACY)).isEqualTo(GOV + "|archived on purpose");
    }

    // ── remove ─────────────────────────────────────────────────────────────────────

    @Test
    void remove_deletesOnlyTheNamedPlayersRedirect() {
        redirects.save(service(), LEGACY, GOV, "first", null);
        redirects.save(service(), OTHER, GOV_B, null, null);

        AccountRedirectChangeResponse change = redirects.remove(service(), LEGACY, (long) GOV);

        assertThat(change.previous()).isEqualTo(new AccountRedirect(LEGACY, GOV, "first"));
        assertThat(change.current()).isNull();
        assertThat(stored(LEGACY)).isNull();
        assertThat(stored(OTHER)).isEqualTo(GOV_B + "|null");
    }

    @Test
    void remove_refusesAStaleOrMissingExpectationAndKeepsTheRedirect() {
        redirects.save(service(), LEGACY, GOV, "first", null);

        ApiException stale = refused(() -> redirects.remove(service(), LEGACY, (long) GOV_B));
        assertThat(stale.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stale.getErrorCode()).isEqualTo("REDIRECT_CHANGED");

        ApiException unspecified = refused(() -> redirects.remove(service(), LEGACY, null));
        assertThat(unspecified.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unspecified.getErrorCode()).isEqualTo("INVALID_PARAM");

        ApiException scope = refused(() -> redirects.remove(personal(), LEGACY, (long) GOV));
        assertThat(scope.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(stored(LEGACY)).isEqualTo(GOV + "|first");
    }

    @Test
    void remove_reportsARedirectThatIsAlreadyGone() {
        ApiException ex = refused(() -> redirects.remove(service(), LEGACY, (long) GOV));
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ex.getErrorCode()).isEqualTo("REDIRECT_NOT_FOUND");
    }

    // ── over HTTP ──────────────────────────────────────────────────────────────────

    private String serviceBearer() {
        TestTokens tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        return "Bearer " + tokens.service();
    }

    @Test
    void http_putAndDeleteReturnWhatChanged() throws Exception {
        String bearer = serviceBearer();
        String path = "/api/v1/admin/account-redirects/" + LEGACY;

        mvc.perform(put(path)
                        .header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":" + GOV + ",\"note\":\"legacy ledger\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previous").doesNotExist())
                .andExpect(jsonPath("$.current.playerUuid").value(LEGACY.toString()))
                .andExpect(jsonPath("$.current.accountId").value(GOV))
                .andExpect(jsonPath("$.current.note").value("legacy ledger"));
        assertThat(stored(LEGACY)).isEqualTo(GOV + "|legacy ledger");

        mvc.perform(delete(path).header("Authorization", bearer).param("expectedAccountId", String.valueOf(GOV)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previous.accountId").value(GOV))
                .andExpect(jsonPath("$.current").doesNotExist());
        assertThat(stored(LEGACY)).isNull();
    }

    @Test
    void http_malformedRequestsAreRefusedInTheErrorEnvelope() throws Exception {
        String bearer = serviceBearer();
        String path = "/api/v1/admin/account-redirects/" + LEGACY;
        redirects.save(service(), LEGACY, GOV, "first", null);

        mvc.perform(delete(path).header("Authorization", bearer))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_PARAM"));
        mvc.perform(put(path)
                        .header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"no target\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_BODY"));
        mvc.perform(put("/api/v1/admin/account-redirects/not-a-uuid")
                        .header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":" + GOV + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_PARAM"));

        assertThat(stored(LEGACY)).isEqualTo(GOV + "|first");
    }
}
