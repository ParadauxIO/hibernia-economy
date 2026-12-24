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

/**
 * {@code POST /api/v1/transfers} pays a government account by its account ID
 * (PAR-574), over real HTTP with an ordinary PERSONAL key. The public route has
 * no by-name lookup for government accounts, so the account ID is how an app
 * pays a department; a destination-type restriction would break that.
 */
class TransferByAccountIdIT extends EmbeddedDbIT {

    private static final int PAYER = (int) TestTokens.PERSONAL_ACCOUNT;
    private static final int DEPARTMENT = 42;

    @Autowired
    private SecretKey signingKey;

    private TestTokens tokens;

    @BeforeEach
    void seed() {
        tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        insertAccount(PAYER, "PERSONAL", TestTokens.PERSONAL_OWNER, "Payer");
        insertAccount(DEPARTMENT, "GOVERNMENT", null, "Department of Transport");
        seedBalance(PAYER, "100.00");
        seedBalance(DEPARTMENT, "0.00");
    }

    @Test
    void personalKey_paysGovernmentAccountByAccountId() throws Exception {
        mvc.perform(post("/api/v1/transfers")
                        .header("Authorization", "Bearer " + tokens.personal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toAccountId\":" + DEPARTMENT + ",\"amount\":\"25.00\",\"memo\":\"Permit fee\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fromAccountId").value(PAYER))
                .andExpect(jsonPath("$.toAccountId").value(DEPARTMENT))
                .andExpect(jsonPath("$.amount").value("25.00"));

        assertThat(rowCount("ledger_txns")).isEqualTo(1);
        assertThat(rowCount("ledger_postings")).isEqualTo(2);
        assertThat(matBalance(PAYER)).isEqualByComparingTo("75.00");
        assertThat(matBalance(DEPARTMENT)).isEqualByComparingTo("25.00");
    }
}
