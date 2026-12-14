package net.democracycraft.inttests.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.time.Duration;
import java.util.UUID;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.DbGate;
import net.democracycraft.inttests.support.Inv;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.PaperRestart;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Trades;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Stopping the server while a ChestShop trade is between its goods and money legs (PAR-590).
 * {@code ChestShop#onDisable} drains in-flight trades before the plugin goes away, so the trade
 * the buyer was promised finishes: after the restart the ledger, the chest and the buyer's saved
 * inventory all agree, and nothing is waiting in the recovery table. Dedicated disposable profile
 * only, like {@link ServerRestartTest}.
 */
@EnabledIfEnvironmentVariable(named = "IT_RESTART_ENABLED", matches = "true")
class TradeShutdownDrainTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Test
    void stoppingTheServerWithATradeInFlightDrainsItAndLeavesTheWorldConsistent() throws Exception {
        String sellerName = Usernames.fresh("DrnS"), buyerName = Usernames.fresh("DrnB");
        UUID sellerId, buyerId;
        int sellerAccount, buyerAccount, sellerPostings, buyerPostings, stock;
        ChestShopFixture shop = ChestShopFixture.create();
        try (MockPlayer seller = MockPlayer.connectLocal(sellerName);
                MockPlayer buyer = MockPlayer.connectLocal(buyerName)) {
            sellerId = seller.getUuid();
            buyerId = buyer.getUuid();
            Ledger.waitForPersonalBalance(sellerId, TIMEOUT);
            Ledger.waitForPersonalBalance(buyerId, TIMEOUT);
            RconClient.send("diag warmname " + sellerName);
            shop.setupSellShop(sellerName, 2, 37, "diamond");
            stock = Inv.chestCount(shop.chestPos(), "DIAMOND");
            sellerAccount = Ledger.personalAccountId(sellerId).orElseThrow();
            buyerAccount = Ledger.personalAccountId(buyerId).orElseThrow();
            sellerPostings = Ledger.postingsCountForAccount(sellerAccount);
            buyerPostings = Ledger.postingsCountForAccount(buyerAccount);

            // Park the trade after its goods moved and before its money does, then stop the server.
            long logOffset = PaperRestart.logLength();
            ProcessHandle paper = PaperRestart.runnerPaper();
            try (DbGate gate = DbGate.holdSettlement(buyerAccount)) {
                shop.startBuy(buyer, buyerName);
                gate.awaitParked(TIMEOUT);
                assertThat(Trades.inFlight()).isEqualTo(1);
                assertThat(Inv.chestCount(shop.chestPos(), "DIAMOND")).isEqualTo(stock - 2);
                assertThat(Ledger.personalBalance(buyerId).orElseThrow()).isEqualByComparingTo("10000");

                RconClient.send("save-all flush");
                PaperRestart.requestStop(paper);
                // ChestShop is now disabling and waiting for the parked trade; open the gate so it can finish.
                PaperRestart.awaitLog("Disabling ChestShop", logOffset, Duration.ofSeconds(60));
                gate.release();
            }
            PaperRestart.awaitExit(paper, Duration.ofSeconds(90));
            String shutdownLog = PaperRestart.logFrom(logOffset);
            assertThat(shutdownLog).as("the drain finished inside its deadline")
                    .doesNotContain("trade(s) still in flight");
        }

        Process restarted = PaperRestart.start();
        try {
            assertThat(RconClient.send("diag plugin ChestShop")).contains("enabled=true");
            try (MockPlayer seller = MockPlayer.connectLocal(sellerName);
                    MockPlayer buyer = MockPlayer.connectLocal(buyerName)) {
                Barrier.settle();
                assertThat(Ledger.personalBalance(buyerId).orElseThrow()).isEqualByComparingTo("9963");
                assertThat(Ledger.personalBalance(sellerId).orElseThrow()).isEqualByComparingTo("10037");
                assertThat(Ledger.postingsCountForAccount(buyerAccount)).isEqualTo(buyerPostings + 1);
                assertThat(Ledger.postingsCountForAccount(sellerAccount)).isEqualTo(sellerPostings + 1);
                assertThat(Inv.playerCount(buyerName, "DIAMOND")).as("the buyer's saved inventory").isEqualTo(2);
                assertThat(Inv.chestCount(shop.chestPos(), "DIAMOND")).isEqualTo(stock - 2);
                assertThat(Market.saleIdsForCustomer(buyerId)).hasSize(1);
                assertThat(RconClient.send("diag traderecovery")).contains("rows=0");
                assertThat(Perms.check(buyerName, "chestshop.find")).isNotEqualTo("offline");

                // The shop trades normally after the restart.
                shop.clickBuy(buyer, buyerName);
                assertThat(Ledger.personalBalance(buyerId).orElseThrow()).isEqualByComparingTo("9926");
                assertThat(Ledger.personalBalance(sellerId).orElseThrow()).isEqualByComparingTo("10074");
                assertThat(Inv.playerCount(buyerName, "DIAMOND")).isEqualTo(4);
                shop.close();
            }
        } finally {
            PaperRestart.stop(restarted);
        }
    }
}
