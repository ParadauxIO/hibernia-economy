package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

class DeveloperKeyIT extends EmbeddedDbIT {

    private static final String BASE = "/api/v1/admin/developer/keys";
    private static final UUID ALICE = UUID.fromString("a11ce000-0000-0000-0000-000000000001");
    private static final UUID BOB = UUID.fromString("b0b00000-0000-0000-0000-000000000002");
    private static final int ALICE_ACCOUNT = 100;
    private static final int BOB_ACCOUNT = 101;
    private static final int FIRM = 7;
    private static final int FIRM_ACCOUNT = 200;

    @Autowired
    private SecretKey signingKey;

    @Autowired
    private ObjectMapper json;

    @MockitoBean
    private FeatureFlagService flags;

    private TestTokens tokens;

    @BeforeEach
    void seed() {
        when(flags.isEnabled(DeveloperAppGate.FLAG)).thenReturn(true);
        tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        insertAccount(ALICE_ACCOUNT, "PERSONAL", ALICE, "alice");
        insertAccount(BOB_ACCOUNT, "PERSONAL", BOB, "bob");
        insertAccount(FIRM_ACCOUNT, "BUSINESS", ALICE, "firm till");
        insertFirm(FIRM, "Widgets", ALICE, FIRM_ACCOUNT);
        linkFirmAccount(FIRM, FIRM_ACCOUNT);
        link(ALICE);
        link(BOB);
    }

    private void link(UUID player) {
        exec("INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin) VALUES (?, ?)", ps -> {
            ps.setString(1, player.toString());
            ps.setBytes(2, EmbeddedMariaDb.uuidBytes(player));
        });
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, UUID player, String body)
            throws Exception {
        request.header("Authorization", "Bearer " + tokens.service());
        if (player != null) request.header("X-Acting-Player", player.toString());
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(body);
        return mvc.perform(request).andReturn().getResponse();
    }

    private record Issued(long keyId, String token) {}

    private Issued issued(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        var node = json.readTree(response.getContentAsString());
        assertThat(node.get("expiresAt").asString()).isNotBlank();
        return new Issued(node.get("keyId").asLong(), node.get("token").asString());
    }

    private Issued personal(UUID player) throws Exception {
        return issued(send(post(BASE), player, "{\"type\":\"PERSONAL\"}"));
    }

    private Issued business() throws Exception {
        return issued(send(post(BASE), ALICE, "{\"type\":\"BUSINESS\",\"firmId\":7}"));
    }

    private MockHttpServletResponse me(String token) throws Exception {
        return mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andReturn()
                .getResponse();
    }

    private void assertRefusedEverywhere(UUID player, long keyId, int status) throws Exception {
        assertThat(send(post(BASE + "/" + keyId + "/reissue"), player, null).getStatus())
                .isEqualTo(status);
        assertThat(send(post(BASE + "/" + keyId + "/revoke"), player, null).getStatus())
                .isEqualTo(status);
        assertThat(send(patch(BASE + "/" + keyId), player, "{\"label\":\"mine\"}")
                        .getStatus())
                .isEqualTo(status);
    }

    private long rows(String where) {
        return rowCount("api_keys WHERE " + where);
    }

    @Test
    void anIssuedKeyWorksAndItsTokenIsNotStored() throws Exception {
        Issued key = issued(send(post(BASE), ALICE, "{\"type\":\"PERSONAL\",\"label\":\"  bot  \"}"));

        assertThat(me(key.token()).getStatus()).isEqualTo(200);
        assertThat(rows("key_id = " + key.keyId() + " AND label = 'bot' AND account_id = " + ALICE_ACCOUNT))
                .isEqualTo(1);

        Issued firmKey = issued(
                send(post(BASE), ALICE, "{\"type\":\"BUSINESS\",\"firmId\":7,\"accountId\":" + FIRM_ACCOUNT + "}"));
        assertThat(me(firmKey.token()).getStatus()).isEqualTo(200);
    }

    @Test
    void reissueSupersedesTheOldToken() throws Exception {
        Issued first = personal(ALICE);
        Issued second = issued(send(post(BASE + "/" + first.keyId() + "/reissue"), ALICE, null));

        assertThat(me(first.token()).getContentAsString()).contains("TOKEN_SUPERSEDED");
        assertThat(me(second.token()).getStatus()).isEqualTo(200);
    }

    @Test
    void anotherPlayersKeyCannotBeManaged() throws Exception {
        Issued key = personal(ALICE);
        Issued firmKey = business();

        assertRefusedEverywhere(BOB, key.keyId(), 403);
        assertRefusedEverywhere(BOB, firmKey.keyId(), 403);

        assertThat(me(key.token()).getStatus()).isEqualTo(200);
        assertThat(me(firmKey.token()).getStatus()).isEqualTo(200);
        assertThat(rows("label IS NOT NULL")).isZero();
    }

    @Test
    void anotherPlayersAccountOrFirmCannotBeUsed() throws Exception {
        assertThat(send(post(BASE), BOB, "{\"type\":\"PERSONAL\",\"accountId\":" + ALICE_ACCOUNT + "}")
                        .getStatus())
                .isEqualTo(404);
        assertThat(send(post(BASE), BOB, "{\"type\":\"BUSINESS\",\"firmId\":7}").getStatus())
                .isEqualTo(403);
        assertThat(send(post(BASE), ALICE, "{\"type\":\"BUSINESS\",\"firmId\":7,\"accountId\":" + BOB_ACCOUNT + "}")
                        .getStatus())
                .isEqualTo(404);
    }

    @Test
    void controlOfABusinessKeyFollowsTheProprietor() throws Exception {
        Issued key = business();
        exec(
                "UPDATE firm SET proprietor_uuid_bin = ? WHERE firm_id = 7",
                ps -> ps.setBytes(1, EmbeddedMariaDb.uuidBytes(BOB)));

        assertRefusedEverywhere(ALICE, key.keyId(), 403);

        Issued reissued = issued(send(post(BASE + "/" + key.keyId() + "/reissue"), BOB, null));
        assertThat(me(reissued.token()).getStatus()).isEqualTo(200);
        exec(
                "UPDATE api_keys SET label = 'x' WHERE owner_uuid_bin = ? AND key_id = " + key.keyId(),
                ps -> ps.setBytes(1, EmbeddedMariaDb.uuidBytes(BOB)));
        assertThat(rows("label = 'x'")).isEqualTo(1);
    }

    @Test
    void aDisbandedFirmIssuesAndReissuesNothing() throws Exception {
        Issued key = business();
        archiveFirm(FIRM);
        assertThat(send(post(BASE), ALICE, "{\"type\":\"BUSINESS\",\"firmId\":7}")
                        .getStatus())
                .isEqualTo(409);
        assertThat(send(post(BASE + "/" + key.keyId() + "/reissue"), ALICE, null)
                        .getStatus())
                .isEqualTo(409);
    }

    @Test
    void revocationIsTerminalAndStopsWebhooks() throws Exception {
        Issued key = personal(ALICE);
        long webhook = insertSubscription(
                ALICE, "PERSONAL", ALICE_ACCOUNT, null, "https://example.com/hook", "s".repeat(64), true, 0);
        exec("UPDATE webhook_subscription SET api_key_id = " + key.keyId(), ps -> {});

        assertThat(send(post(BASE + "/" + key.keyId() + "/revoke"), ALICE, null).getStatus())
                .isEqualTo(204);

        assertThat(me(key.token()).getContentAsString()).contains("TOKEN_REVOKED");
        assertThat(subscriptionActive(webhook)).isFalse();
        assertThat(send(post(BASE + "/" + key.keyId() + "/reissue"), ALICE, null)
                        .getStatus())
                .isEqualTo(409);
    }

    @Test
    void labelsAreSetClearedAndChecked() throws Exception {
        Issued key = personal(ALICE);
        String path = BASE + "/" + key.keyId();
        assertThat(send(patch(path), ALICE, "{\"label\":\"till\"}").getStatus()).isEqualTo(204);
        assertThat(rows("label = 'till'")).isEqualTo(1);
        assertThat(send(patch(path), ALICE, "{\"label\":\"a\\u202Eb\"}").getStatus())
                .isEqualTo(400);
        assertThat(send(patch(path), ALICE, "{\"label\":\"" + "a".repeat(65) + "\"}")
                        .getStatus())
                .isEqualTo(400);
        assertThat(send(patch(path), ALICE, "{\"label\":\" \"}").getStatus()).isEqualTo(204);
        assertThat(rows("label IS NOT NULL")).isZero();
    }

    @Test
    void governmentAndServiceKeysAreRefused() throws Exception {
        for (String type : new String[] {"GOVERNMENT", "SERVICE", "personal"}) {
            assertThat(send(post(BASE), ALICE, "{\"type\":\"" + type + "\"}").getStatus())
                    .isEqualTo(400);
        }
        assertRefusedEverywhere(TestTokens.GOVERNMENT_OWNER, TestTokens.GOVERNMENT_KEY, 403);
        link(TestTokens.GOVERNMENT_OWNER);
        link(TestTokens.SERVICE_OWNER);
        assertRefusedEverywhere(TestTokens.GOVERNMENT_OWNER, TestTokens.GOVERNMENT_KEY, 403);
        assertRefusedEverywhere(TestTokens.SERVICE_OWNER, TestTokens.SERVICE_KEY, 403);
        assertThat(isKeyRevoked(TestTokens.SERVICE_KEY)).isFalse();
        assertThat(isKeyRevoked(TestTokens.GOVERNMENT_KEY)).isFalse();
    }

    @Test
    void anActingLinkedPlayerAndTheGateAreRequired() throws Exception {
        String body = "{\"type\":\"PERSONAL\"}";
        assertThat(send(post(BASE), null, body).getStatus()).isEqualTo(403);
        UUID unlinked = UUID.randomUUID();
        insertAccount(300, "PERSONAL", unlinked, "unlinked");
        assertThat(send(post(BASE), unlinked, body).getStatus()).isEqualTo(403);

        when(flags.isEnabled(DeveloperAppGate.FLAG)).thenReturn(false);
        MockHttpServletResponse closed = send(post(BASE), ALICE, body);
        assertThat(closed.getStatus()).isEqualTo(404);
        assertThat(closed.getContentAsString()).contains("FEATURE_DISABLED");
        assertThat(rows("account_id IN (100, 300)")).isZero();
    }
}
