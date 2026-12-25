package io.paradaux.treasuryrestapi.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * The admin firm rename over HTTP: the body without {@code renameCorporateAccount} keeps the response
 * it always had, and the opt-in flag adds {@code renamedAccountIds} (PAR-501).
 */
class AdminFirmRenameIT extends EmbeddedDbIT {

    @Autowired
    private SecretKey signingKey;

    private TestTokens tokens;

    @BeforeEach
    void seed() {
        tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        insertFirm(10, "Acme");
        insertAccount(2, "BUSINESS", null, "Acme Corporate Account");
        linkFirmAccount(10, 2);
    }

    private ResultActions rename(String body) throws Exception {
        return mvc.perform(post("/api/v1/admin/firms/10/rename")
                .header("Authorization", "Bearer " + tokens.service())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String accountLabel() throws Exception {
        try (var c = dataSource.getConnection();
                var st = c.createStatement();
                var rs = st.executeQuery("SELECT display_name FROM accounts WHERE account_id = 2")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void withoutTheFlag_theResponseHasNoRenamedAccountIdsAndTheLabelIsUntouched() throws Exception {
        String json = rename("{\"newName\":\"Acme-Firm\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.firmId").value(10))
                .andExpect(jsonPath("$.displayName").value("Acme-Firm"))
                .andExpect(jsonPath("$.archived").value(false))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(json).doesNotContain("renamedAccountIds");
        assertThat(accountLabel()).isEqualTo("Acme Corporate Account");
    }

    @Test
    void explicitFalse_behavesLikeAbsent() throws Exception {
        String json = rename("{\"newName\":\"Acme-Firm\",\"renameCorporateAccount\":false}")
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(json).doesNotContain("renamedAccountIds");
        assertThat(accountLabel()).isEqualTo("Acme Corporate Account");
    }

    @Test
    void withTheFlag_theResponseListsTheRenamedAccounts() throws Exception {
        rename("{\"newName\":\"Acme-Firm\",\"renameCorporateAccount\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Acme-Firm"))
                .andExpect(jsonPath("$.renamedAccountIds.length()").value(1))
                .andExpect(jsonPath("$.renamedAccountIds[0]").value(2));
        assertThat(accountLabel()).isEqualTo("Acme-Firm Corporate Account");
    }
}
