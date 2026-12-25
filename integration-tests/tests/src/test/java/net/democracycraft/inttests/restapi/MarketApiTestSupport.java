package net.democracycraft.inttests.restapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Predicate;
import net.democracycraft.inttests.support.ApiTokens;
import net.democracycraft.inttests.support.RestApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** Authenticated market requests use an isolated key for each test's request budget. */
abstract class MarketApiTestSupport {
    /** The longest a reloaded market figure is given to show a recorded trade. */
    private static final Duration MARKET_RELOAD_TIMEOUT = Duration.ofSeconds(90);

    private ApiTokens.IssuedKey marketKey;

    @BeforeEach
    void createMarketKey() {
        marketKey = ApiTokens.mintServiceKey(UUID.randomUUID());
    }

    @AfterEach
    void revokeMarketKey() {
        if (marketKey != null) ApiTokens.revokeInDb(marketKey.keyId());
    }

    protected String marketToken() {
        return marketKey.token();
    }

    /**
     * Reads {@code path} until {@code ready} accepts the body, and returns the last body read.
     * The item list and the market totals are reloaded in the background, so a recorded trade
     * shows in them a little later. The caller asserts on the result, so a figure that never
     * arrives fails with the caller's own message.
     */
    protected JsonNode awaitMarket(String path, Predicate<JsonNode> ready) throws InterruptedException {
        long deadline = System.nanoTime() + MARKET_RELOAD_TIMEOUT.toNanos();
        JsonNode body = marketGet(path);
        while (!ready.test(body) && System.nanoTime() < deadline) {
            Thread.sleep(1500); // Stays inside the request budget of the test's key.
            body = marketGet(path);
        }
        return body;
    }

    private JsonNode marketGet(String path) {
        var response = RestApi.call("GET", path, marketToken(), null);
        assertThat(response.status()).as("%s: %s", path, response.body()).isEqualTo(200);
        return response.json();
    }
}
