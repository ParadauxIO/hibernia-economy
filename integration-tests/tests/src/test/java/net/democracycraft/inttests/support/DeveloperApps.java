package net.democracycraft.inttests.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.RestApi.Response;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Developer apps (wiki/developer-apps.md) through their public routes: the Explorer-facing
 * admin routes with a SERVICE key and an acting player, and the app-facing API. SQL is used
 * only for what this stack has no route for (an Explorer identity, an admin role) and for
 * reads the Explorer makes from the database itself.
 */
public final class DeveloperApps {

    public static final String FLAG = "treasury.developer_apps";
    /** A declared public range, an address inside it and one outside it. */
    public static final String DECLARED_RANGE = "8.8.8.0/24";
    public static final String DECLARED = "8.8.8.8";
    public static final String UNDECLARED = "9.9.9.9";

    /** Covers the REST API's and the plugins' flag refresh and the plugin's 20 s session poll. */
    private static final Duration FLAG_TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static String service;

    /** A registered app and the player responsible for it. */
    public record App(String id, UUID developer) {}

    /** A credential as the app presents it. */
    public record Credential(long id, String token) {}

    public static synchronized String service() {
        if (service == null) service = ApiTokens.mintServiceKey(UUID.randomUUID()).token();
        return service;
    }

    // ------------------------------------------------------------------ setup with no route

    /** An Explorer identity for the player, which a developer and an approver both need. */
    public static void linkIdentity(MockPlayer player) {
        update("INSERT INTO explorer_identity (keycloak_sub, player_uuid_bin, minecraft_name) "
                + "VALUES (?, UNHEX(REPLACE(?, '-', '')), ?)",
                "it-" + player.getUuid(), player.getUuid().toString(), player.getUsername());
    }

    /** The Explorer admin role, which holds {@code apps.preview} and the staff permissions. */
    public static void grantAdminRole(UUID player) {
        update("INSERT INTO explorer_role (player_uuid_bin, role) VALUES (UNHEX(REPLACE(?, '-', '')), 'admin')",
                player.toString());
    }

    public static void removeAdminRole(UUID player) {
        update("DELETE FROM explorer_role WHERE player_uuid_bin = UNHEX(REPLACE(?, '-', '')) AND role = 'admin'",
                player.toString());
    }

    /** A connected player with a starting balance and an Explorer identity. */
    public static MockPlayer player(String prefix) {
        MockPlayer player = MockPlayer.connectLocal(Usernames.fresh(prefix));
        try {
            Ledger.waitForPersonalBalance(player.getUuid(), Duration.ofSeconds(10));
            linkIdentity(player);
            return player;
        } catch (RuntimeException | AssertionError e) {
            player.close();
            throw e;
        }
    }

    /** A staff member who is not any app's developer. */
    public static UUID reviewer() {
        UUID reviewer = UUID.randomUUID();
        grantAdminRole(reviewer);
        return reviewer;
    }

    // ------------------------------------------------------------------ developer and staff routes

    /** A player route under {@code /admin/developer}. */
    public static Response developer(UUID actor, String method, String path, Object body) {
        return RestApi.call(method, "/admin/developer" + path, service(), body == null ? null : json(body), actor);
    }

    /** A staff route under {@code /admin/apps/{appId}}. */
    public static Response staff(UUID actor, String method, App app, String path, Object body) {
        return RestApi.call(method, "/admin/apps/" + app.id() + path, service(),
                body == null ? null : json(body), actor);
    }

    public static Map<String, Object> fields(String name, String... permissions) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.put("description", "Integration test app");
        fields.put("permissions", Arrays.asList(permissions));
        fields.put("permissionReason", "Exercises the live suite");
        fields.put("supportContact", "support@example.com");
        fields.put("discordHandle", "integration");
        fields.put("backupContact", "backup@example.com");
        fields.put("hostingProvider", "local");
        return fields;
    }

    public static App register(UUID developer, String name, String... permissions) {
        Response r = developer(developer, "POST", "/apps", fields(name, permissions));
        assertThat(r.status()).as("register: %s", r.body()).isEqualTo(200);
        return new App(r.json().path("appId").asText(), developer);
    }

    public static void submit(App app) {
        Response r = developer(app.developer(), "POST", "/apps/" + app.id() + "/submit", Map.of("termsVersion", 1));
        assertThat(r.status()).as("submit: %s", r.body()).isEqualTo(204);
    }

    public static void approve(App app, UUID reviewer) {
        Response r = staff(reviewer, "POST", app, "/versions/" + newestVersion(app) + "/decision",
                Map.of("decision", "APPROVE"));
        assertThat(r.status()).as("approve: %s", r.body()).isEqualTo(204);
    }

    /** Registered, submitted and approved. */
    public static App approved(UUID developer, UUID reviewer, String name, String... permissions) {
        App app = register(developer, name, permissions);
        submit(app);
        approve(app, reviewer);
        return app;
    }

    public static Credential credential(App app) {
        Response r = developer(app.developer(), "POST", "/apps/" + app.id() + "/credentials", null);
        assertThat(r.status()).as("credential: %s", r.body()).isEqualTo(200);
        Credential credential = new Credential(r.json().path("credentialId").asLong(), r.json().path("token").asText());
        assertThat(credential.token()).startsWith("hbapp_" + credential.id() + "_");
        return credential;
    }

    public static void declare(App app, String cidr) {
        Response r = developer(app.developer(), "POST", "/apps/" + app.id() + "/addresses", Map.of("cidr", cidr));
        assertThat(r.status()).as("declare %s: %s", cidr, r.body()).isEqualTo(200);
    }

    /** Sets the app's webhook for the first time and returns its signing secret. */
    public static String webhook(App app, String url) {
        Response r = developer(app.developer(), "PUT", "/apps/" + app.id() + "/webhook",
                Map.of("targetUrl", url, "active", true));
        assertThat(r.status()).as("webhook: %s", r.body()).isEqualTo(200);
        return r.json().path("secret").asText();
    }

    // ------------------------------------------------------------------ the customer's side

    /** The connect body for approving the version now in force. */
    public static Map<String, Object> approval(App app, int accountId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", "approve");
        body.put("versionId", versionInForce(app));
        body.put("accountId", accountId);
        return body;
    }

    /** The connect body for approving a paying app with its caps. */
    public static Map<String, Object> approval(App app, int accountId, String paymentLimit, String dailyLimit) {
        Map<String, Object> body = approval(app, accountId);
        body.put("paymentLimit", paymentLimit);
        body.put("dailyLimit", dailyLimit);
        return body;
    }

    public static Response connect(UUID customer, App app, Map<String, Object> body) {
        return developer(customer, "POST", "/connect/" + app.id(), body);
    }

    /** Connects and returns the new grant's id, checking the lower-case status. */
    public static String connected(UUID customer, App app, Map<String, Object> body, String status) {
        Response r = connect(customer, app, body);
        assertThat(r.status()).as("connect: %s", r.body()).isEqualTo(200);
        assertThat(r.json().path("status").asText()).isEqualTo(status);
        return r.json().path("grantId").asText();
    }

    /** {@code /treasuryapi apps confirm <grantId>}, returning once the grant is active. */
    public static void confirm(MockPlayer customer, String grantId) {
        awaitInGame(customer, true);
        customer.drainMessages();
        customer.chatCommand("/treasuryapi apps confirm " + grantId);
        customer.awaitMessageContaining("Confirmed.", Duration.ofSeconds(10));
        Barrier.settle(customer);
    }

    // ------------------------------------------------------------------ the app's side

    public static Response app(Credential credential, String method, String path, String grantId, Object body,
                               Map<String, String> extraHeaders) {
        Map<String, String> headers = new LinkedHashMap<>(extraHeaders);
        if (grantId != null) headers.put("X-Grant-Id", grantId);
        return RestApi.callWithHeaders(method, "/app" + path, credential.token(), body == null ? null : json(body), headers);
    }

    public static Response get(Credential credential, String path, String grantId) {
        return app(credential, "GET", path, grantId, null, Map.of());
    }

    public static Response link(Credential credential, String customerRef) {
        return app(credential, "POST", "/links", null, Map.of("customerRef", customerRef), Map.of());
    }

    public static Map<String, Object> paymentBody(int toAccountId, String amount) {
        return Map.of("toAccountId", toAccountId, "amount", amount, "memo", "app payment");
    }

    /** A payment as the gateway would forward it from {@link #DECLARED}. */
    public static Response pay(Credential credential, String grantId, int toAccountId, String amount) {
        return pay(credential, grantId, toAccountId, amount, UUID.randomUUID().toString());
    }

    public static Response pay(Credential credential, String grantId, int toAccountId, String amount, String key) {
        return pay(credential, grantId, toAccountId, amount, key, Map.of("X-Envoy-External-Address", DECLARED));
    }

    public static Response pay(Credential credential, String grantId, int toAccountId, String amount, String key,
                               Map<String, String> addressHeaders) {
        Map<String, String> headers = new LinkedHashMap<>(addressHeaders);
        headers.put("Idempotency-Key", key);
        return app(credential, "POST", "/payments", grantId, paymentBody(toAccountId, amount), headers);
    }

    public static void assertRefused(Response response, int status, String error) {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
        assertThat(response.error()).as(response.body()).isEqualTo(error);
    }

    public static int account(MockPlayer player) {
        return Ledger.personalAccountId(player.getUuid()).orElseThrow();
    }

    public static void assertBalance(MockPlayer player, String expected) {
        assertThat(Ledger.personalBalance(player.getUuid()).orElseThrow()).isEqualByComparingTo(expected);
    }

    // ------------------------------------------------------------------ flag propagation

    /** Waits until the REST API has read the flag, using a route that changes nothing. */
    public static void awaitRestGate(UUID playerWithoutPreview, boolean open) {
        String expected = open ? "APP_NOT_FOUND" : "FEATURE_DISABLED";
        Await.untilEquals("the REST developer app gate to be " + (open ? "open" : "closed"),
                () -> developer(playerWithoutPreview, "DELETE", "/apps/" + UUID.randomUUID() + "/webhook", null)
                        .error(), expected, FLAG_TIMEOUT);
    }

    /** Waits until the plugin shows, or hides, {@code /treasuryapi apps} for the online player. */
    public static void awaitInGame(MockPlayer player, boolean open) {
        Await.until(player.getUsername() + (open ? " to get" : " to lose") + " /treasuryapi apps",
                () -> Perms.check(player.getUsername(), "treasuryapi.apps"),
                r -> r.startsWith("has=" + open), FLAG_TIMEOUT);
    }

    // ------------------------------------------------------------------ reads the Explorer makes

    public static long newestVersion(App app) {
        return number("SELECT MAX(v.version_id) FROM developer_app_version v "
                + "JOIN developer_app a ON a.app_id = v.app_id WHERE a.public_id = ?", app.id());
    }

    public static long versionInForce(App app) {
        return number("SELECT COALESCE(a.live_version_id, MAX(v.version_id)) FROM developer_app a "
                + "JOIN developer_app_version v ON v.app_id = a.app_id WHERE a.public_id = ? "
                + "GROUP BY a.app_id, a.live_version_id", app.id());
    }

    public static String grantStatus(String grantId) {
        return rows("SELECT status FROM developer_app_grant WHERE public_id = ?", grantId).getFirst().getFirst();
    }

    public static List<String> eventTypes(App app) {
        return rows("SELECT e.event_type FROM developer_app_event e JOIN developer_app a ON a.app_id = e.app_id "
                + "WHERE a.public_id = ? ORDER BY e.event_id", app.id()).stream().map(List::getFirst).toList();
    }

    public static long number(String sql, Object... args) {
        return Long.parseLong(rows(sql, args).getFirst().getFirst());
    }

    /** Every row of a query, each column as text. */
    public static List<List<String>> rows(String sql, Object... args) {
        try (Connection c = connect(); PreparedStatement ps = prepare(c, sql, args);
             ResultSet rs = ps.executeQuery()) {
            List<List<String>> rows = new ArrayList<>();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
                rows.add(row);
            }
            return rows;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private static void update(String sql, Object... args) {
        try (Connection c = connect(); PreparedStatement ps = prepare(c, sql, args)) {
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
        return ps;
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(DevServer.DB_URL, DevServer.DB_USER, DevServer.DB_PASSWORD);
    }

    private static String json(Object body) {
        try {
            return JSON.writeValueAsString(body);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private DeveloperApps() {}
}
