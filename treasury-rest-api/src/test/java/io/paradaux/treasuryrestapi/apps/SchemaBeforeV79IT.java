package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.paradaux.treasuryrestapi.service.ApiActivityRecorder;
import io.paradaux.treasuryrestapi.service.AppExpiryService;
import io.paradaux.treasuryrestapi.service.AppSchema;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** With both flags off, the API works on a database that V79 has not reached. */
class SchemaBeforeV79IT extends AppIT {

    private static final List<String> TABLES = List.of(
            "developer_app",
            "developer_app_version",
            "developer_terms_acceptance",
            "developer_app_credential",
            "developer_app_address",
            "developer_app_domain",
            "developer_app_link",
            "developer_app_grant",
            "developer_app_event",
            "developer_app_webhook",
            "api_activity",
            "api_address_usage");

    @Autowired
    private AppSchema schema;

    @Autowired
    private AppExpiryService expiry;

    @Autowired
    private ApiActivityRecorder recorder;

    private String personal;

    @BeforeEach
    void withdrawV79() {
        developerApps(false);
        TestTokens tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        personal = tokens.personal();
        insertAccount((int) TestTokens.PERSONAL_ACCOUNT, "PERSONAL", TestTokens.PERSONAL_OWNER, "from");
        seedBalance((int) TestTokens.PERSONAL_ACCOUNT, "100.00");
        for (String table : TABLES) sql("RENAME TABLE " + table + " TO withdrawn_" + table);
        sql("ALTER TABLE api_keys RENAME COLUMN label TO withdrawn_label");
        // The answer is remembered once the tables have been seen.
        ReflectionTestUtils.setField(schema, "present", false);
    }

    @AfterEach
    void restoreV79() {
        sql("ALTER TABLE api_keys RENAME COLUMN withdrawn_label TO label");
        for (String table : TABLES) sql("RENAME TABLE withdrawn_" + table + " TO " + table);
    }

    @Test
    void paymentsAndReadsWithAnApiKeyWork() throws Exception {
        ok(send(MockMvcRequestBuilders.get("/api/v1/auth/me").header("Authorization", "Bearer " + personal)));
        ok(send(MockMvcRequestBuilders.post("/api/v1/transfers")
                .header("Authorization", "Bearer " + personal)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountId\":" + PAYEE_ACCOUNT + ",\"amount\":\"5.00\"}")));

        assertThat(balance(PAYEE_ACCOUNT)).isEqualTo("5.00");
        assertThatCode(recorder::flushAddressCounts).doesNotThrowAnyException();
    }

    @Test
    void theFeatureIsClosedInsteadOfFailing() {
        refused(
                send(MockMvcRequestBuilders.get("/api/v1/app")
                        .header("Authorization", "Bearer hbapp_1_" + "a".repeat(43))),
                401,
                "INVALID_TOKEN");
        for (var response : List.of(
                explorer("POST", "/developer/apps", DEVELOPER, fields("balance.read")),
                explorer("POST", "/developer/keys", DEVELOPER, Map.of("type", "PERSONAL")))) {
            assertThat(response.getStatus()).isEqualTo(404);
        }
        assertThatCode(expiry::expire).doesNotThrowAnyException();
    }
}
