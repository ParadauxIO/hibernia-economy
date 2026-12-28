package net.democracycraft.inttests.restapi;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.ApiTokens;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.DeveloperApps.App;
import net.democracycraft.inttests.support.DeveloperApps.Credential;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi;
import net.democracycraft.inttests.support.RestApi.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static net.democracycraft.inttests.support.DeveloperApps.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;

/** App credentials and API keys stay on their own routes, and access ends the moment it is withdrawn. */
class DeveloperAppAccessTest {

    private static ReleaseFlags.Flag flag;

    @BeforeAll
    static void open() throws SQLException {
        flag = ReleaseFlags.enable(DeveloperApps.FLAG);
        DeveloperApps.awaitRestGate(UUID.randomUUID(), true);
    }

    @AfterAll
    static void restore() throws SQLException {
        if (flag != null) flag.close();
    }

    @Test
    void appCredentialsAndApiKeysAreRefusedOnEachOthersRoutes() {
        try (MockPlayer developer = DeveloperApps.player("AKd");
             MockPlayer customer = DeveloperApps.player("AKc")) {
            UUID reviewer = DeveloperApps.reviewer();
            App app = DeveloperApps.approved(developer.getUuid(), reviewer, "Keys " + developer.getUsername(),
                    "balance.read", "payments.create");
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            Credential credential = DeveloperApps.credential(app);
            String grant = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), "10.00", "20.00"), "pending");
            DeveloperApps.confirm(customer, grant);
            int from = DeveloperApps.account(customer);
            int to = DeveloperApps.account(developer);
            String transfer = "{\"toAccountId\":" + to + ",\"amount\":\"1.00\"}";
            String adminTransfer = "{\"fromAccountId\":" + from + ",\"toAccountId\":" + to + ",\"amount\":\"1.00\"}";

            for (String[] route : new String[][]{
                    {"POST", "/transfers", transfer},
                    {"POST", "/admin/transfers", adminTransfer},
                    {"GET", "/accounts/" + from + "/balance", null},
                    {"GET", "/accounts/" + from + "/transactions", null},
                    {"GET", "/firms/me", null},
                    {"POST", "/auth/rotate", null},
                    {"POST", "/webhooks", "{\"url\":\"https://example.com/hook\"}"},
                    {"POST", "/admin/developer/connect/" + app.id(), "{\"decision\":\"decline\"}"}}) {
                Response r = RestApi.callWithHeaders(route[0], route[1], credential.token(), route[2],
                        java.util.Map.of("X-Grant-Id", grant));
                assertThat(r.status()).as("app credential on %s %s: %s", route[0], route[1], r.body()).isEqualTo(403);
                assertThat(r.error()).isEqualTo("FORBIDDEN");
            }

            String personal = ApiTokens.issuePersonal(customer.getUsername(), customer).token();
            for (String token : List.of(personal, DeveloperApps.service())) {
                for (Response r : List.of(
                        RestApi.call("GET", "/app", token, null),
                        RestApi.call("GET", "/app/grants", token, null),
                        RestApi.callWithHeaders("GET", "/app/account", token, null, java.util.Map.of("X-Grant-Id", grant)),
                        RestApi.callWithHeaders("GET", "/app/transactions", token, null, java.util.Map.of("X-Grant-Id", grant)),
                        RestApi.call("POST", "/app/links", token, "{\"customerRef\":\"x\"}"),
                        RestApi.callWithHeaders("POST", "/app/payments", token, transfer, java.util.Map.of("X-Grant-Id", grant,
                                "Idempotency-Key", UUID.randomUUID().toString(),
                                "X-Envoy-External-Address", DeveloperApps.DECLARED)))) {
                    assertRefused(r, 403, "FORBIDDEN");
                }
            }
            String guessed = "hbapp_" + credential.id() + "_" + "A".repeat(43);
            assertRefused(RestApi.call("GET", "/app", guessed, null), 401, "INVALID_TOKEN");
            assertBalance(customer, "10000.00");
            assertBalance(developer, "10000.00");

            // Another app cannot use, or see, this grant.
            App other = DeveloperApps.approved(developer.getUuid(), reviewer, "Other " + developer.getUsername(),
                    "balance.read", "payments.create");
            DeveloperApps.declare(other, DeveloperApps.DECLARED_RANGE);
            Credential foreign = DeveloperApps.credential(other);
            assertRefused(DeveloperApps.get(foreign, "/grants/" + grant, null), 404, "GRANT_NOT_FOUND");
            assertRefused(DeveloperApps.get(foreign, "/account", grant), 404, "GRANT_NOT_FOUND");
            assertRefused(DeveloperApps.get(foreign, "/transactions", grant), 404, "GRANT_NOT_FOUND");
            assertRefused(DeveloperApps.pay(foreign, grant, to, "1.00"), 404, "GRANT_NOT_FOUND");
            assertThat(DeveloperApps.get(foreign, "/grants", null).json().path("grants")).isEmpty();
            assertBalance(customer, "10000.00");
            assertBalance(developer, "10000.00");
        }
    }

    @Test
    void suspensionResumeCredentialRevocationAndDeletionTakeEffectAtOnce() {
        try (MockPlayer developer = DeveloperApps.player("ASd");
             MockPlayer customer = DeveloperApps.player("ASc")) {
            UUID staff = DeveloperApps.reviewer();
            App app = DeveloperApps.approved(developer.getUuid(), staff, "Stop " + developer.getUsername(),
                    "balance.read", "payments.create");
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            Credential first = DeveloperApps.credential(app);
            Credential second = DeveloperApps.credential(app);
            String grant = DeveloperApps.connected(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), "10.00", "100.00"), "pending");
            DeveloperApps.confirm(customer, grant);
            int to = DeveloperApps.account(developer);
            paid(DeveloperApps.pay(first, grant, to, "1.00"));

            assertThat(DeveloperApps.staff(staff, "POST", app, "/suspend", java.util.Map.of("reason", "review"))
                    .status()).isEqualTo(204);
            assertRefused(DeveloperApps.pay(first, grant, to, "1.00"), 403, "APP_SUSPENDED");
            assertRefused(DeveloperApps.get(second, "/account", grant), 403, "APP_SUSPENDED");
            assertRefused(DeveloperApps.link(first, "x"), 403, "APP_SUSPENDED");
            assertRefused(DeveloperApps.connect(customer.getUuid(), app,
                    DeveloperApps.approval(app, DeveloperApps.account(customer), "1.00", "1.00")),
                    403, "APP_SUSPENDED");
            assertThat(DeveloperApps.get(first, "", null).json().path("status").asText()).isEqualTo("SUSPENDED");
            assertBalance(customer, "9999.00");

            assertThat(DeveloperApps.staff(staff, "POST", app, "/resume", java.util.Map.of("reason", "cleared"))
                    .status()).isEqualTo(204);
            paid(DeveloperApps.pay(first, grant, to, "1.00"));
            assertBalance(customer, "9998.00");

            assertThat(DeveloperApps.developer(developer.getUuid(), "DELETE",
                    "/apps/" + app.id() + "/credentials/" + first.id(), null).status()).isEqualTo(204);
            assertRefused(DeveloperApps.pay(first, grant, to, "1.00"), 401, "TOKEN_REVOKED");
            assertRefused(DeveloperApps.get(first, "/account", grant), 401, "TOKEN_REVOKED");
            paid(DeveloperApps.pay(second, grant, to, "1.00"));
            assertBalance(customer, "9997.00");

            assertThat(DeveloperApps.developer(developer.getUuid(), "DELETE", "/apps/" + app.id(), null).status())
                    .isEqualTo(204);
            assertRefused(DeveloperApps.pay(second, grant, to, "1.00"), 401, "TOKEN_REVOKED");
            assertRefused(DeveloperApps.get(second, "", null), 401, "TOKEN_REVOKED");
            assertThat(DeveloperApps.grantStatus(grant)).isEqualTo("REVOKED");
            assertBalance(customer, "9997.00");
            assertBalance(developer, "10003.00");
        }
    }

    private static void paid(Response response) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
    }
}
