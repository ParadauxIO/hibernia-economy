package io.paradaux.treasuryrestapi.apps;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.paradaux.treasuryrestapi.service.WebhookDispatcherService;
import io.paradaux.treasuryrestapi.util.HmacSha256;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** App events through the real dispatcher to a local receiver. */
@TestPropertySource(
        properties = {
            "treasury.webhook.enabled=true",
            "treasury.webhook.max-attempts=2",
            "treasury.webhook.failure-threshold=2",
            "treasury.webhook.initial-delay-ms=600000",
            "treasury.webhook.poll-ms=600000",
        })
class AppWebhookIT extends AppIT {

    private record Received(Map<String, String> headers, byte[] body) {}

    private static final List<Received> RECEIVED = new CopyOnWriteArrayList<>();
    private static final AtomicInteger ANSWER = new AtomicInteger(200);
    private static final HttpServer SERVER = start();

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/hook", exchange -> {
                var headers = new java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
                exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, values.getFirst()));
                RECEIVED.add(new Received(headers, exchange.getRequestBody().readAllBytes()));
                exchange.sendResponseHeaders(ANSWER.get(), -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void target(DynamicPropertyRegistry registry) {
        registry.add(
                "treasury.webhook.insecure-test-targets",
                () -> "127.0.0.1:" + SERVER.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
    }

    @Autowired
    WebhookDispatcherService dispatcher;

    @BeforeEach
    void reset() {
        RECEIVED.clear();
        ANSWER.set(200);
    }

    private String webhook(TestApp app) {
        return ok(explorer(
                        "PUT",
                        "/developer/apps/" + app.id() + "/webhook",
                        DEVELOPER,
                        Map.of(
                                "targetUrl",
                                "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/hook")))
                .get("secret")
                .asString();
    }

    @Test
    void eventsAreSignedAndSentOnce() {
        TestApp app = approvedApp(ALL);
        String secret = webhook(app);
        String grant = ok(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null))
                .get("grantId")
                .asString();

        dispatcher.tick();
        dispatcher.tick();

        // Only what happened after the webhook existed.
        assertThat(RECEIVED).hasSize(1);
        Received sent = RECEIVED.getFirst();
        assertThat(sent.headers().get("X-Treasury-Event")).isEqualTo("grant.pending");
        assertThat(sent.headers().get("X-Treasury-Signature")).isEqualTo(HmacSha256.sign(secret, sent.body()));
        var event = json.readTree(new String(sent.body(), StandardCharsets.UTF_8));
        assertThat(event.get("appId").asString()).isEqualTo(app.id());
        assertThat(event.get("grant").get("id").asString()).isEqualTo(grant);
        assertThat(event.get("grant").get("permissions")).hasSize(3);
        assertThat(event.get("grant").get("dailyLimit").asString()).isEqualTo("250.00");
        assertThat(column("SELECT delivery_status FROM developer_app_event WHERE event_type = 'grant.pending'"))
                .containsExactly("DELIVERED");
    }

    @Test
    void aFailingWebhookIsRetriedThenDisabled() {
        TestApp app = approvedApp(ALL);
        webhook(app);
        ANSWER.set(500);
        String test = "/developer/apps/" + app.id() + "/webhook/test";
        ok(explorer("POST", test, DEVELOPER, null));
        ok(explorer("POST", test, DEVELOPER, null));

        dispatcher.tick();
        assertThat(column("SELECT delivery_status FROM developer_app_event WHERE event_type = 'webhook.test'"))
                .containsOnly("PENDING");
        sql("UPDATE developer_app_event SET next_attempt_at = CURRENT_TIMESTAMP(3) - INTERVAL 1 SECOND");
        dispatcher.tick();

        assertThat(column("SELECT delivery_status FROM developer_app_event WHERE event_type = 'webhook.test'"))
                .containsOnly("FAILED");
        assertThat(value("SELECT active FROM developer_app_webhook")).isEqualTo("0");
        refused(explorer("POST", test, DEVELOPER, null), 409, "WEBHOOK_INACTIVE");
    }

    @Test
    void theTickExpiresGrants() {
        TestApp app = approvedApp(ALL);
        ok(connect(app, CUSTOMER, CUSTOMER_ACCOUNT, null));
        sql("UPDATE developer_app_grant SET created_at = CURRENT_TIMESTAMP(3) - INTERVAL 25 HOUR");

        dispatcher.tick();

        assertThat(column("SELECT status FROM developer_app_grant")).containsExactly("EXPIRED");
    }
}
