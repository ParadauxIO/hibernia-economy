package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import io.paradaux.treasuryrestapi.service.DeveloperAppGate;
import io.paradaux.treasuryrestapi.service.FeatureFlagService;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb;
import io.paradaux.treasuryrestapi.testsupport.TestTokens;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Seeds and request helpers for developer app tests, driven over HTTP as callers would. */
abstract class AppIT extends EmbeddedDbIT {

    static final UUID DEVELOPER = UUID.fromString("de000000-0000-0000-0000-000000000001");
    static final UUID CUSTOMER = UUID.fromString("c0000000-0000-0000-0000-000000000002");
    static final UUID STAFF = UUID.fromString("5a000000-0000-0000-0000-000000000003");
    static final UUID PAYEE = UUID.fromString("9a000000-0000-0000-0000-000000000004");

    static final int DEVELOPER_ACCOUNT = 1;
    static final int CUSTOMER_ACCOUNT = 2;
    static final int PAYEE_ACCOUNT = 3;
    static final int FIRM_ACCOUNT = 4;
    static final int FIRM = 10;

    /** Inside the range every app declares. */
    static final String DECLARED = "8.8.8.8";

    @MockitoBean
    FeatureFlagService flags;

    @Autowired
    SecretKey signingKey;

    @Autowired
    ObjectMapper json;

    String service;

    @BeforeEach
    void seed() {
        developerApps(true);
        TestTokens tokens = new TestTokens(signingKey, this::insertTestTokenKey);
        tokens.seedAll();
        service = tokens.service();
        // Ids are not reused between tests, so neither are the per-app rate limit buckets.
        sql("ALTER TABLE developer_app AUTO_INCREMENT = "
                + ThreadLocalRandom.current().nextInt(1, 1_000_000_000));
        for (UUID player : List.of(DEVELOPER, CUSTOMER, STAFF, PAYEE)) {
            insertPlayer(player, "p" + player.toString().substring(0, 2));
            link(player);
        }
        insertAccount(DEVELOPER_ACCOUNT, "PERSONAL", DEVELOPER, "Developer");
        insertAccount(CUSTOMER_ACCOUNT, "PERSONAL", CUSTOMER, "Customer");
        insertAccount(PAYEE_ACCOUNT, "PERSONAL", PAYEE, "Payee");
        insertAccount(FIRM_ACCOUNT, "BUSINESS", null, "Firm till");
        insertFirm(FIRM, "Customer Co", CUSTOMER, null);
        linkFirmAccount(FIRM, FIRM_ACCOUNT);
        for (int account : new int[] {DEVELOPER_ACCOUNT, CUSTOMER_ACCOUNT, FIRM_ACCOUNT}) {
            seedBalance(account, "1000.00");
        }
        seedBalance(PAYEE_ACCOUNT, "0.00");
    }

    void developerApps(boolean enabled) {
        when(flags.isEnabled(DeveloperAppGate.FLAG)).thenReturn(enabled);
    }

    void link(UUID player) {
        sql("INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin) VALUES (?,?)", player.toString(), player);
    }

    void unlink(UUID player) {
        sql("DELETE FROM explorer_identity WHERE player_uuid_bin = ?", player);
    }

    void grantPreview(UUID player) {
        sql("INSERT IGNORE INTO explorer_role_definition (role_key, name) VALUES ('admin','Admin')");
        sql("INSERT IGNORE INTO explorer_role_permission (role_key, permission) VALUES ('admin','apps.preview')");
        sql("INSERT IGNORE INTO explorer_role (player_uuid_bin, role) VALUES (?, 'admin')", player);
    }

    // ── database ────────────────────────────────────────────────────────────

    void sql(String statement, Object... args) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(statement)) {
            bind(ps, args);
            ps.execute();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    String value(String query, Object... args) {
        List<String> rows = column(query, args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    List<String> column(String query, Object... args) {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(query)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> rows = new ArrayList<>();
                while (rs.next()) rows.add(rs.getString(1));
                return rows;
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void bind(PreparedStatement ps, Object[] args) throws Exception {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i] instanceof UUID uuid ? EmbeddedMariaDb.uuidBytes(uuid) : args[i]);
        }
    }

    List<String> events(String type) {
        return column("SELECT payload FROM developer_app_event WHERE event_type = ? ORDER BY event_id", type);
    }

    String balance(int account) {
        return value("SELECT balance FROM account_balances_mat WHERE account_id = ?", account);
    }

    String spent(String grantId) {
        return value("SELECT spent FROM developer_app_grant WHERE public_id = ?", grantId);
    }

    // ── requests ────────────────────────────────────────────────────────────

    MockHttpServletResponse send(MockHttpServletRequestBuilder request) {
        try {
            return mvc.perform(request).andReturn().getResponse();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A call from Explorer on behalf of {@code actor}. */
    MockHttpServletResponse explorer(String method, String path, UUID actor, Object body) {
        MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(method), "/api/v1/admin" + path)
                .header("Authorization", "Bearer " + service)
                .header("X-Acting-Player", actor.toString());
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return send(request);
    }

    JsonNode body(MockHttpServletResponse response) {
        try {
            return json.readTree(response.getContentAsString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    JsonNode ok(MockHttpServletResponse response) {
        try {
            assertThat(response.getStatus()).as(response.getContentAsString()).isBetween(200, 204);
            return response.getContentAsString().isEmpty() ? null : body(response);
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    void refused(MockHttpServletResponse response, int status, String code) {
        try {
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
            assertThat(response.getContentAsString()).contains("\"error\":\"" + code + "\"");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── building blocks ─────────────────────────────────────────────────────

    static java.util.Map<String, Object> fields(String... permissions) {
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("name", "Shop bot");
        fields.put("description", "Pays suppliers");
        fields.put("permissions", List.of(permissions));
        fields.put("permissionReason", "To pay");
        fields.put("returnUrl", "https://example.com/done");
        fields.put("supportContact", "support");
        fields.put("discordHandle", "dev");
        fields.put("backupContact", "backup");
        fields.put("hostingProvider", "host");
        return fields;
    }

    static final String[] ALL = {"balance.read", "transactions.read", "payments.create"};

    /** An app with a draft, a credential and a declared address. */
    TestApp draftApp(String... permissions) {
        String id = ok(explorer("POST", "/developer/apps", DEVELOPER, fields(permissions)))
                .get("appId")
                .asString();
        String token = ok(explorer("POST", "/developer/apps/" + id + "/credentials", DEVELOPER, null))
                .get("token")
                .asString();
        ok(explorer("POST", "/developer/apps/" + id + "/addresses", DEVELOPER, java.util.Map.of("cidr", "8.8.8.0/24")));
        return new TestApp(id, token);
    }

    TestApp approvedApp(String... permissions) {
        TestApp app = draftApp(permissions);
        submit(app);
        decide(app, "APPROVE", STAFF);
        return app;
    }

    void submit(TestApp app) {
        ok(explorer("POST", "/developer/apps/" + app.id() + "/submit", DEVELOPER, java.util.Map.of("termsVersion", 1)));
    }

    MockHttpServletResponse decide(TestApp app, String decision, UUID reviewer) {
        String version = value(
                "SELECT MAX(v.version_id) FROM developer_app_version v JOIN developer_app a ON a.app_id = v.app_id "
                        + "WHERE a.public_id = ?",
                app.id());
        return explorer(
                "POST",
                "/apps/" + app.id() + "/versions/" + version + "/decision",
                reviewer,
                java.util.Map.of("decision", decision, "note", "note"));
    }

    MockHttpServletResponse connect(TestApp app, UUID player, int account, String linkToken) {
        java.util.Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("decision", "approve");
        request.put("versionId", versionInForce(app));
        request.put("accountId", account);
        request.put("paymentLimit", "100");
        request.put("dailyLimit", "250");
        request.put("linkToken", linkToken);
        return explorer("POST", "/developer/connect/" + app.id(), player, request);
    }

    /** The live version, or the newest while none is approved. */
    long versionInForce(TestApp app) {
        return Long.parseLong(value(
                "SELECT COALESCE(a.live_version_id, (SELECT MAX(v.version_id) FROM developer_app_version v "
                        + "WHERE v.app_id = a.app_id)) FROM developer_app a WHERE a.public_id = ?",
                app.id()));
    }

    /** A grant, confirmed as the in-game command would when it is pending. */
    String activeGrant(TestApp app, UUID player, int account) {
        String grant = ok(connect(app, player, account, null)).get("grantId").asString();
        confirm(grant);
        return grant;
    }

    void confirm(String grant) {
        sql("UPDATE developer_app_grant SET status = 'ACTIVE' WHERE public_id = ?", grant);
    }

    record TestApp(String id, String token) {}

    MockHttpServletRequestBuilder asApp(String method, String path, TestApp app, String grant) {
        MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(method), "/api/v1/app" + path)
                .header("Authorization", "Bearer " + app.token())
                .header("X-Envoy-External-Address", DECLARED);
        if (grant != null) request.header("X-Grant-Id", grant);
        return request;
    }

    MockHttpServletResponse get(TestApp app, String path, String grant) {
        return send(asApp("GET", path, app, grant));
    }

    MockHttpServletResponse pay(TestApp app, String grant, String amount, String key) {
        return pay(app, grant, amount, key, DECLARED);
    }

    MockHttpServletResponse pay(TestApp app, String grant, String amount, String key, String address) {
        MockHttpServletRequestBuilder request = request(HttpMethod.POST, "/api/v1/app/payments")
                .header("Authorization", "Bearer " + app.token())
                .header("X-Grant-Id", grant)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("toAccountId", PAYEE_ACCOUNT, "amount", amount)));
        if (address != null) request.header("X-Envoy-External-Address", address);
        return send(request);
    }
}
