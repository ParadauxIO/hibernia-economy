package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.paradaux.treasuryrestapi.mapper.ApiActivityMapper;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class ApiActivityIT extends EmbeddedDbIT {

    private static final int FROM = (int) TestTokens.PERSONAL_ACCOUNT;
    private static final int TO = 500;

    @Autowired
    private SecretKey signingKey;

    @Autowired
    private ApiActivityRecorder recorder;

    @Autowired
    private TransferService transfers;

    @MockitoBean
    private FeatureFlagService flags;

    @MockitoSpyBean
    private ApiActivityMapper mapper;

    private TestTokens tokens;

    @BeforeEach
    void seed() {
        recorder.flushAddressCounts();
        clearInvocations(mapper);
        when(flags.isEnabled(ApiActivityRecorder.FLAG)).thenReturn(true);
        tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        insertAccount(FROM, "PERSONAL", TestTokens.PERSONAL_OWNER, "from");
        insertAccount(TO, "PERSONAL", null, "to");
        seedBalance(FROM, "100.00");
        seedBalance(TO, "0.00");
    }

    private MockHttpServletRequestBuilder transfer(String amount) {
        return post("/api/v1/transfers")
                .header("Authorization", "Bearer " + tokens.personal())
                .header("User-Agent", "test-agent")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"toAccountId\":" + TO + ",\"amount\":\"" + amount + "\"}");
    }

    private int perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    /** The only activity row. */
    private Map<String, Object> row() throws Exception {
        assertThat(rowCount("api_activity")).isEqualTo(1);
        try (var c = dataSource.getConnection();
                var st = c.createStatement();
                ResultSet rs =
                        st.executeQuery("SELECT key_id, app_id, LOWER(BIN_TO_UUID(authority_uuid_bin)) AS authority, "
                                + "method, route, outcome, txn_id, source_ip, user_agent FROM api_activity")) {
            rs.next();
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                row.put(rs.getMetaData().getColumnLabel(i), rs.getString(i));
            }
            return row;
        }
    }

    @Test
    void aPaymentIsRecordedOnceWithItsTransaction() throws Exception {
        assertThat(perform(transfer("5.00").header("X-Envoy-External-Address", "203.0.113.7")))
                .isEqualTo(200);

        Map<String, Object> row = row();
        assertThat(row.get("key_id")).isEqualTo(String.valueOf(TestTokens.PERSONAL_KEY));
        assertThat(row.get("authority")).isEqualTo(TestTokens.PERSONAL_OWNER.toString());
        assertThat(row.get("method")).isEqualTo("POST");
        assertThat(row.get("route")).isEqualTo("/api/v1/transfers");
        assertThat(row.get("outcome")).isEqualTo("200");
        assertThat(row.get("txn_id")).isNotNull();
        assertThat(row.get("source_ip")).isEqualTo("203.0.113.7");
        assertThat(row.get("user_agent")).isEqualTo("test-agent");
    }

    @Test
    void forwardingHeadersAreNotAnAddress() throws Exception {
        perform(transfer("5.00")
                .header("X-Forwarded-For", "198.51.100.1")
                .header("X-Acting-Player-Address", "198.51.100.2"));
        assertThat(row().get("source_ip")).isNull();
        recorder.flushAddressCounts();
        assertThat(rowCount("api_address_usage")).isZero();
    }

    @Test
    void aReplayAddsNoRow() throws Exception {
        assertThat(perform(transfer("5.00").header("Idempotency-Key", "k1"))).isEqualTo(200);
        assertThat(perform(transfer("5.00").header("Idempotency-Key", "k1"))).isEqualTo(200);
        assertThat(rowCount("api_activity")).isEqualTo(1);
    }

    @Test
    void aRefusedRequestIsRecordedWithoutATransaction() throws Exception {
        assertThat(perform(transfer("500.00"))).isEqualTo(422);
        Map<String, Object> row = row();
        assertThat(row.get("outcome")).isEqualTo("422");
        assertThat(row.get("txn_id")).isNull();
    }

    @Test
    void aRecordingFailureRollsThePaymentBack() throws Exception {
        doThrow(new IllegalStateException("write failed"))
                .when(mapper)
                .insertActivity(any(), any(), any(), any(), any(), any(), any(), anyInt(), notNull(), any(), any());

        try {
            assertThat(perform(transfer("5.00"))).isGreaterThanOrEqualTo(500);
        } catch (jakarta.servlet.ServletException expected) {
            assertThat(expected).hasRootCauseMessage("write failed");
        }

        assertThat(rowCount("ledger_txns")).isZero();
        assertThat(matBalance(FROM)).isEqualByComparingTo("100.00");
    }

    @Test
    void nothingIsWrittenOrQueriedWhileTheFlagIsOff() throws Exception {
        when(flags.isEnabled(ApiActivityRecorder.FLAG)).thenReturn(false);
        assertThat(perform(transfer("5.00").header("X-Envoy-External-Address", "203.0.113.7")))
                .isEqualTo(200);
        assertThat(perform(transfer("500.00"))).isEqualTo(422);
        recorder.flushAddressCounts();
        verifyNoInteractions(mapper);
    }

    @Test
    void aPaymentOutsideARequestSucceedsUnrecorded() {
        transfers.executeTransfer(FROM, TO, new BigDecimal("1.00"), "job", UUID.randomUUID(), null, false);
        assertThat(rowCount("ledger_txns")).isEqualTo(1);
        assertThat(rowCount("api_activity")).isZero();
        assertThatThrownBy(() -> transfers.executeTransfer(
                        FROM, TO, new BigDecimal("1000.00"), "job", UUID.randomUUID(), null, false))
                .hasMessageContaining("insufficient");
    }

    @Test
    void aServiceCallIsAttributedToThePlayerAndTheirAddress() throws Exception {
        UUID player = UUID.randomUUID();
        assertThat(perform(post("/api/v1/admin/transfers")
                        .header("Authorization", "Bearer " + tokens.service())
                        .header("X-Acting-Player", player.toString())
                        .header("X-Acting-Player-Address", "2001:DB8::0001")
                        .header("X-Envoy-External-Address", "203.0.113.7")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromAccountId\":" + FROM + ",\"toAccountId\":" + TO + ",\"amount\":\"2.00\"}")))
                .isEqualTo(200);

        Map<String, Object> row = row();
        assertThat(row.get("authority")).isEqualTo(player.toString());
        assertThat(row.get("source_ip")).isEqualTo("2001:db8::1");
    }

    @Test
    void readsAreCountedPerAddressAcrossFlushesButNotLogged() throws Exception {
        MockHttpServletRequestBuilder read = get("/api/v1/auth/me")
                .header("Authorization", "Bearer " + tokens.personal())
                .header("X-Envoy-External-Address", "203.0.113.7");
        perform(read);
        perform(read);
        recorder.flushAddressCounts();
        perform(read);
        recorder.flushAddressCounts();

        assertThat(rowCount("api_activity")).isZero();
        assertThat(rowCount("api_address_usage WHERE subject_type = 'KEY' AND subject_id = " + TestTokens.PERSONAL_KEY
                        + " AND source_ip = '203.0.113.7' AND requests = 3"))
                .isEqualTo(1);
    }
}
