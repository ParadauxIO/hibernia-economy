package net.democracycraft.inttests.restapi;

import com.fasterxml.jackson.databind.JsonNode;
import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.DeveloperApps;
import net.democracycraft.inttests.support.DeveloperApps.App;
import net.democracycraft.inttests.support.DeveloperApps.Credential;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.ReleaseFlags;
import net.democracycraft.inttests.support.RestApi.Response;
import net.democracycraft.inttests.support.WebhookReceiver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.democracycraft.inttests.support.DeveloperApps.assertBalance;
import static net.democracycraft.inttests.support.DeveloperApps.assertRefused;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A developer app from registration to revocation: review, a customer link, in-game
 * confirmation, reads, a payment and its webhooks, against the real server and REST API.
 */
class DeveloperAppJourneyTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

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
    void anApprovedAppReadsAndPaysOnceTheCustomerConfirmsAndStopsWhenRevoked() throws Exception {
        WebhookReceiver receiver = WebhookReceiver.get();
        try (MockPlayer developer = DeveloperApps.player("AJd");
             MockPlayer customer = DeveloperApps.player("AJc");
             MockPlayer payee = DeveloperApps.player("AJp")) {
            UUID reviewer = DeveloperApps.reviewer();
            String name = "Journey " + developer.getUsername();
            App app = DeveloperApps.register(developer.getUuid(), name,
                    "balance.read", "transactions.read", "payments.create");

            assertRefused(DeveloperApps.developer(developer.getUuid(), "POST", "/apps/" + app.id() + "/submit",
                    Map.of("termsVersion", 999)), 409, "TERMS_OUTDATED");
            DeveloperApps.submit(app);
            assertRefused(DeveloperApps.staff(developer.getUuid(), "POST", app,
                    "/versions/" + DeveloperApps.newestVersion(app) + "/decision", Map.of("decision", "APPROVE")),
                    403, "OWN_APP");
            DeveloperApps.approve(app, reviewer);

            Credential credential = DeveloperApps.credential(app);
            DeveloperApps.declare(app, DeveloperApps.DECLARED_RANGE);
            String path = "app-journey-" + app.id();
            String secret = DeveloperApps.webhook(app, receiver.url(path));

            Response linked = DeveloperApps.link(credential, "order-7788");
            assertThat(linked.status()).as(linked.body()).isEqualTo(200);
            Map<String, Object> approval = DeveloperApps.approval(app, DeveloperApps.account(customer),
                    "10.00", "25.00");
            approval.put("linkToken", linked.json().path("token").asText());
            String grant = DeveloperApps.connected(customer.getUuid(), app, approval, "pending");
            assertRefused(DeveloperApps.connect(customer.getUuid(), app, approval), 409, "LINK_INVALID");

            // Nothing is granted until the customer confirms in game.
            assertRefused(DeveloperApps.pay(credential, grant, DeveloperApps.account(payee), "7.50"),
                    403, "GRANT_NOT_ACTIVE");
            assertRefused(DeveloperApps.get(credential, "/account", grant), 403, "GRANT_NOT_ACTIVE");
            assertBalance(customer, "10000.00");
            assertBalance(payee, "10000.00");

            DeveloperApps.awaitInGame(customer, true);
            customer.drainMessages();
            customer.chatCommand("/treasuryapi apps");
            String entry = customer.awaitMessageContaining(name, TIMEOUT);
            assertThat(entry)
                    .contains(developer.getUsername())
                    .contains("#" + DeveloperApps.account(customer))
                    .contains("$10.00")
                    .contains("$25.00");
            DeveloperApps.confirm(customer, grant);
            assertThat(DeveloperApps.grantStatus(grant)).isEqualTo("ACTIVE");

            Response account = DeveloperApps.get(credential, "/account", grant);
            assertThat(account.status()).as(account.body()).isEqualTo(200);
            assertThat(account.json().path("accountId").asInt()).isEqualTo(DeveloperApps.account(customer));
            assertThat(new BigDecimal(account.json().path("balance").asText())).isEqualByComparingTo("10000.00");

            long checkpoint = Ledger.transactionCheckpoint();
            String key = UUID.randomUUID().toString();
            Response paid = DeveloperApps.pay(credential, grant, DeveloperApps.account(payee), "7.50", key);
            assertThat(paid.status()).as(paid.body()).isEqualTo(200);
            long txn = paid.json().path("txnId").asLong();
            assertBalance(customer, "9992.50");
            assertBalance(payee, "10007.50");
            List<Ledger.Posting> postings = Ledger.postingsOfTxn(txn);
            assertThat(postings).hasSize(2);
            assertThat(postings.stream().map(Ledger.Posting::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo("0");

            Response replay = DeveloperApps.pay(credential, grant, DeveloperApps.account(payee), "7.50", key);
            assertThat(replay.status()).as(replay.body()).isEqualTo(200);
            assertThat(replay.json().path("txnId").asLong()).isEqualTo(txn);
            assertBalance(customer, "9992.50");
            assertBalance(payee, "10007.50");
            // The approver is the ledger initiator, of exactly one transaction.
            assertThat(Ledger.initiatedTransactionCountAfter(customer.getUuid(), checkpoint)).isOne();

            // The feed only shows settled transactions, a few seconds after the payment.
            JsonNode item = Await.until("the payment in the app's transaction feed", () -> {
                Response feed = DeveloperApps.get(credential, "/transactions", grant);
                assertThat(feed.status()).as(feed.body()).isEqualTo(200);
                for (JsonNode each : feed.json().path("items")) {
                    if (each.path("txnId").asLong() == txn) return each;
                }
                return null;
            }, found -> found != null, TIMEOUT);
            assertThat(new BigDecimal(item.path("amount").asText())).isEqualByComparingTo("-7.50");

            WebhookReceiver.Delivery pending = event(receiver, path, "grant.pending");
            WebhookReceiver.Delivery approved = event(receiver, path, "grant.approved");
            for (WebhookReceiver.Delivery delivery : List.of(pending, approved)) {
                assertSigned(delivery, secret);
                assertThat(delivery.json().path("appId").asText()).isEqualTo(app.id());
                assertThat(delivery.json().path("grant").path("id").asText()).isEqualTo(grant);
                assertThat(delivery.json().path("grant").path("customerRef").asText()).isEqualTo("order-7788");
                assertThat(delivery.json().path("grant").path("accountId").asInt())
                        .isEqualTo(DeveloperApps.account(customer));
            }
            assertThat(pending.json().path("grant").path("status").asText()).isEqualTo("PENDING");
            assertThat(approved.json().path("grant").path("status").asText()).isEqualTo("ACTIVE");

            Response revoked = DeveloperApps.developer(customer.getUuid(), "POST",
                    "/grants/" + grant + "/revoke", null);
            assertThat(revoked.status()).as(revoked.body()).isEqualTo(204);
            assertRefused(DeveloperApps.get(credential, "/account", grant), 403, "GRANT_NOT_ACTIVE");
            assertRefused(DeveloperApps.get(credential, "/transactions", grant), 403, "GRANT_NOT_ACTIVE");
            assertRefused(DeveloperApps.pay(credential, grant, DeveloperApps.account(payee), "1.00"),
                    403, "GRANT_NOT_ACTIVE");
            assertBalance(customer, "9992.50");
            assertBalance(payee, "10007.50");
            assertSigned(event(receiver, path, "grant.revoked"), secret);
        }
    }

    @Test
    void approvingAVersionThatIsNoLongerInForceGrantsNothingAndKeepsTheLink() {
        try (MockPlayer developer = DeveloperApps.player("AVd");
             MockPlayer customer = DeveloperApps.player("AVc")) {
            UUID reviewer = DeveloperApps.reviewer();
            App app = DeveloperApps.approved(developer.getUuid(), reviewer, "Versions " + developer.getUsername(),
                    "balance.read");
            Credential credential = DeveloperApps.credential(app);
            Map<String, Object> approval = DeveloperApps.approval(app, DeveloperApps.account(customer));
            approval.put("linkToken", DeveloperApps.link(credential, "v1").json().path("token").asText());

            Response draft = DeveloperApps.developer(developer.getUuid(), "PUT", "/apps/" + app.id() + "/draft",
                    DeveloperApps.fields("Versions v2", "balance.read", "transactions.read"));
            assertThat(draft.status()).as(draft.body()).isEqualTo(204);
            DeveloperApps.submit(app);
            DeveloperApps.approve(app, reviewer);

            assertRefused(DeveloperApps.connect(customer.getUuid(), app, approval), 409, "VERSION_CHANGED");
            assertThat(DeveloperApps.number("SELECT COUNT(*) FROM developer_app_grant g JOIN developer_app a "
                    + "ON a.app_id = g.app_id WHERE a.public_id = ?", app.id())).isZero();

            approval.put("versionId", DeveloperApps.versionInForce(app));
            String grant = DeveloperApps.connected(customer.getUuid(), app, approval, "approved");
            Response view = DeveloperApps.get(credential, "/grants/" + grant, null);
            assertThat(view.json().path("customerRef").asText()).isEqualTo("v1");
            assertThat(view.json().path("permissions")).hasSize(2);
        }
    }

    @Test
    void aPlayerOwnsAtMostTenLiveApps() {
        try (MockPlayer developer = DeveloperApps.player("ALd")) {
            List<App> apps = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                apps.add(DeveloperApps.register(developer.getUuid(), "Limit " + i, "balance.read"));
            }
            assertRefused(DeveloperApps.developer(developer.getUuid(), "POST", "/apps",
                    DeveloperApps.fields("Limit 10", "balance.read")), 409, "APP_LIMIT");
            assertThat(DeveloperApps.number("SELECT COUNT(*) FROM developer_app "
                    + "WHERE responsible_uuid_bin = UNHEX(REPLACE(?, '-', ''))", developer.getUuid().toString()))
                    .isEqualTo(10);

            Response deleted = DeveloperApps.developer(developer.getUuid(), "DELETE",
                    "/apps/" + apps.getFirst().id(), null);
            assertThat(deleted.status()).as(deleted.body()).isEqualTo(204);
            DeveloperApps.register(developer.getUuid(), "Replacement", "balance.read");
        }
    }

    private static WebhookReceiver.Delivery event(WebhookReceiver receiver, String path, String type) {
        WebhookReceiver.Delivery delivery =
                receiver.awaitPath(path, body -> body.path("type").asText().equals(type), TIMEOUT);
        assertThat(delivery.header("X-Treasury-Event")).isEqualTo(type);
        return delivery;
    }

    private static void assertSigned(WebhookReceiver.Delivery delivery, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        assertThat(delivery.header("X-Treasury-Signature"))
                .isEqualToIgnoringCase("sha256=" + HexFormat.of().formatHex(mac.doFinal(delivery.rawBody())));
    }
}
