package net.democracycraft.inttests.chestshop;

import io.paradaux.mockclient.MockPlayer;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code LOG_TRANSACTIONS} decides whether each trade writes its "X bought ... from Y" line to
 * the server log (PAR-572). Busy servers turn it off to keep the console readable; the ledger
 * still records every trade.
 */
@EnabledIfEnvironmentVariable(named = "IT_SERVER_DIR", matches = ".+")
class TransactionLoggingConfigTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final BigDecimal STARTING = new BigDecimal("10000");
    private static final int PRICE = 7;

    @Test
    void tradesAreLoggedOnlyWhileLogTransactionsIsOn() throws Exception {
        String seller = Usernames.fresh("Lts");
        String buyer = Usernames.fresh("Ltb");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
             MockPlayer b = MockPlayer.connectLocal(buyer);
             ChestShopFixture shop = ChestShopFixture.create()) {
            Ledger.waitForPersonalBalance(s.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(seller, 1, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            String line = buyer + " bought 1 Dirt for " + PRICE + ".00 from " + seller;

            try {
                RconClient.send("diag config logTransactions true");
                shop.clickBuy(b, buyer);
                Ledger.waitForPersonalBalance(b.getUuid(), STARTING.subtract(BigDecimal.valueOf(PRICE)), TIMEOUT);
                Await.until("trade line in the server log", () -> count(line), n -> n == 1, TIMEOUT);

                RconClient.send("diag config logTransactions false");
                shop.clickBuy(b, buyer);
                Ledger.waitForPersonalBalance(b.getUuid(), STARTING.subtract(BigDecimal.valueOf(2L * PRICE)), TIMEOUT);
                Barrier.settle();

                // Logging is asynchronous, so prove the silent trade stayed silent: after one
                // more logged trade there must be exactly two lines, not three.
                RconClient.send("diag config logTransactions true");
                shop.clickBuy(b, buyer);
                Ledger.waitForPersonalBalance(b.getUuid(), STARTING.subtract(BigDecimal.valueOf(3L * PRICE)), TIMEOUT);
                Await.until("second logged trade", () -> count(line), n -> n >= 2, TIMEOUT);
                Barrier.settle();
                assertThat(count(line)).isEqualTo(2);
            } finally {
                RconClient.send("diag config logTransactions true");
            }
        }
    }

    private static long count(String text) {
        Path log = Path.of(System.getenv("IT_SERVER_DIR"), "logs", "latest.log");
        try (var lines = Files.lines(log)) {
            return lines.filter(l -> l.contains(text)).count();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + log, e);
        }
    }
}
