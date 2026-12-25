package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.paradaux.treasuryrestapi.mapper.WebhookDeliveryMapper;
import io.paradaux.treasuryrestapi.model.DueDelivery;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Time and batch bounds on webhook delivery (ADT-270): one send has an overall time limit
 * that covers the response body, and each subscription takes a bounded share of a batch of
 * due deliveries.
 */
@TestPropertySource(
        properties = {
            "treasury.webhook.enabled=true",
            "treasury.webhook.settlement-lag-seconds=0",
            "treasury.webhook.max-attempts=5",
            "treasury.webhook.retry-base-seconds=30",
            "treasury.webhook.http-timeout-ms=1500",
            "treasury.webhook.initial-delay-ms=600000",
            "treasury.webhook.poll-ms=600000",
            "treasury.webhook.paced-hosts=none.invalid",
        })
class WebhookDeliveryBoundsIT extends EmbeddedDbIT {

    private static final UUID INITIATOR = UUID.fromString("99999999-9999-9999-9999-999999999999");
    private static final CountDownLatch HELD_OPEN = new CountDownLatch(1);
    private static final HttpServer SERVER = start();

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r);
                t.setDaemon(true);
                return t;
            }));
            server.createContext("/ok", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            // Status and headers go out, and the body stays open past the send limit.
            server.createContext("/slow", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('x');
                exchange.getResponseBody().flush();
                try {
                    HELD_OPEN.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void testTarget(DynamicPropertyRegistry registry) {
        registry.add(
                "treasury.webhook.insecure-test-targets",
                () -> "127.0.0.1:" + SERVER.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
        HELD_OPEN.countDown();
    }

    @Autowired
    private WebhookDispatcherService dispatcher;

    @Autowired
    private WebhookDeliveryMapper deliveries;

    private long subscription(int accountId, String path) {
        insertAccount(accountId, "PERSONAL", placeholderOwner(accountId), "Account " + accountId);
        String url = "http://127.0.0.1:" + SERVER.getAddress().getPort() + path;
        return insertSubscription(
                placeholderOwner(accountId), "PERSONAL", accountId, null, url, "s".repeat(64), true, 0);
    }

    private long due(long subscription, int accountId) {
        long txn = insertSettledTxn(accountId, "10.00", "pay", INITIATOR);
        return insertDueDelivery(subscription, txn, accountId, 0);
    }

    @Test
    void aSendPastItsTimeLimitIsRetriedAndOtherSubscriptionsAreDelivered() {
        long slow = due(subscription(1, "/slow"), 1);
        long healthy = due(subscription(2, "/ok"), 2);

        long started = System.nanoTime();
        dispatcher.tick();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs).as("tick duration").isLessThan(8_000);
        assertThat(deliveryStatus(slow)).isEqualTo("PENDING");
        assertThat(deliveryAttempts(slow)).isEqualTo(1);
        assertThat(secondsUntilNextAttempt(slow)).isBetween(25L, 31L);
        assertThat(deliveryStatus(healthy)).isEqualTo("DELIVERED");
    }

    @Test
    void aTickWithOneSubscriptionEndsWithinTheSendLimit() {
        long slow = due(subscription(1, "/slow"), 1);

        long started = System.nanoTime();
        dispatcher.tick();
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs).as("tick duration").isLessThan(8_000);
        assertThat(deliveryAttempts(slow)).isEqualTo(1);
        assertThat(deliveryStatus(slow)).isEqualTo("PENDING");
    }

    @Test
    void eachSubscriptionTakesABoundedShareOfTheDueBatch() {
        long busy = subscription(1, "/ok");
        long quiet = subscription(2, "/ok");
        List<Long> busyIds = new ArrayList<>();
        for (int i = 0; i < 30; i++) busyIds.add(due(busy, 1));
        long quietId = due(quiet, 2);

        List<DueDelivery> batch = deliveries.findDue(25, true);

        assertThat(batch).hasSize(21);
        assertThat(batch.stream().filter(d -> d.getSubscriptionId() == busy).map(DueDelivery::getDeliveryId))
                .containsExactlyElementsOf(busyIds.subList(0, 20));
        assertThat(batch.stream().map(DueDelivery::getDeliveryId)).contains(quietId);
        // Oldest due first, delivery id breaking ties.
        assertThat(batch).extracting(DueDelivery::getDeliveryId).isSorted();
    }
}
