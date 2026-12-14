package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.democracycraft.inttests.support.Await;
import net.democracycraft.inttests.support.Barrier;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.DbGate;
import net.democracycraft.inttests.support.Inv;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.LedgerFaults;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.Perms;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Trades;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/**
 * A buyer who quits while their trade's money leg is in flight (PAR-590). The goods have already
 * moved and the player has been saved with them, so the trade must either finish (money settles:
 * nothing to undo) or, if the money fails, be recorded for staff instead of reversed into a
 * stale in-memory inventory. Either way goods are neither duplicated nor lost.
 */
class AsyncTradeDisconnectTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal STARTING = new BigDecimal("10000");
    private static final int QTY = 5;
    private static final int PRICE = 100;

    @Test
    void buyerQuittingDuringTheMoneyLegStillPaysOnceAndKeepsTheGoodsAfterRejoin() {
        String seller = Usernames.fresh("DqS"), buyer = Usernames.fresh("DqB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                ChestShopFixture shop = ChestShopFixture.create()) {
            MockPlayer b = MockPlayer.connectLocal(buyer);
            // GriefPrevention otherwise refuses a login within 60 s of the last logout.
            Perms.grant(buyer, "griefprevention.spam");
            Ledger.waitForPersonalBalance(s.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            java.util.UUID buyerId = b.getUuid();
            int buyerAccount = Ledger.personalAccountId(buyerId).orElseThrow();
            long checkpoint = Ledger.transactionCheckpoint();
            int recoveryBefore = recoveryRows();

            try (DbGate gate = DbGate.holdSettlement(buyerAccount)) {
                shop.startBuy(b, buyer);
                gate.awaitParked(TIMEOUT);
                assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - QTY);

                b.close();
                awaitOffline(buyer);
                gate.release();
            }
            Trades.awaitSettled();

            assertThat(Ledger.personalBalance(buyerId).orElseThrow())
                    .as("the buyer was charged exactly once")
                    .isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo("10100");
            assertThat(Ledger.initiatedTransactionCountAfter(buyerId, checkpoint))
                    .isEqualTo(1);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - QTY);
            Market.waitForSaleCount(buyerId, 1, TIMEOUT);
            assertThat(recoveryRows()).as("nothing needed recovering").isEqualTo(recoveryBefore);

            // The saved player holds the goods they paid for, once.
            try (MockPlayer back = MockPlayer.connectLocal(buyer)) {
                Barrier.settle(back);
                assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(QTY);
                assertThat(Ledger.personalBalance(back.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            }
        }
    }

    @Test
    void buyerQuittingBeforeAFailedMoneyLegIsRecordedForStaffNotReversedIntoAStaleInventory() throws Exception {
        String seller = Usernames.fresh("DfS"), buyer = Usernames.fresh("DfB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                ChestShopFixture shop = ChestShopFixture.create()) {
            MockPlayer b = MockPlayer.connectLocal(buyer);
            // GriefPrevention otherwise refuses a login within 60 s of the last logout.
            Perms.grant(buyer, "griefprevention.spam");
            Ledger.waitForPersonalBalance(s.getUuid(), STARTING, TIMEOUT);
            Ledger.waitForPersonalBalance(b.getUuid(), STARTING, TIMEOUT);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            java.util.UUID buyerId = b.getUuid();
            int buyerAccount = Ledger.personalAccountId(buyerId).orElseThrow();
            int postings = Ledger.postingsCountForAccount(buyerAccount);
            long checkpoint = Ledger.transactionCheckpoint();
            int recoveryBefore = recoveryRows();

            // The gate is installed first so it parks the debit; the fault then rejects it.
            try (DbGate gate = DbGate.holdSettlement(buyerAccount);
                    AutoCloseable fault = LedgerFaults.rejectDebits(buyerAccount)) {
                shop.startBuy(b, buyer);
                gate.awaitParked(TIMEOUT);
                b.close();
                awaitOffline(buyer);
                gate.release();
                Await.until("the failed trade to be recorded for staff", Trades::inFlight, n -> n == 0, TIMEOUT);
                Await.until("a trade_recovery row", AsyncTradeDisconnectTest::recoveryRows,
                        n -> n == recoveryBefore + 1, TIMEOUT);
            }

            assertThat(Ledger.personalBalance(buyerId).orElseThrow()).as("no money moved").isEqualByComparingTo(STARTING);
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.postingsCountForAccount(buyerAccount)).isEqualTo(postings);
            assertThat(Ledger.initiatedTransactionCountAfter(buyerId, checkpoint)).isZero();
            assertThat(Market.saleCountForCustomer(buyerId)).isZero();
            assertThat(latestRecoveryEvidence()).contains("player:").contains(buyerId.toString())
                    .contains("direction: BUY").contains("100");

            // Goods are conserved: the player was saved holding them, the shop lost them, and the
            // evidence says so; none are duplicated back into the chest or lost.
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - QTY);
            try (MockPlayer back = MockPlayer.connectLocal(buyer)) {
                Barrier.settle(back);
                assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(QTY);
                assertThat(Inv.playerCount(buyer, "DIRT") + Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock);
            }
        }
    }

    private static void awaitOffline(String name) {
        Await.until(name + " to be offline", () -> Perms.check(name, "chestshop.find"), "offline"::equals, TIMEOUT);
    }

    private static final Pattern ROWS = Pattern.compile("rows=(\\d+)");

    private static int recoveryRows() {
        Matcher m = ROWS.matcher(RconClient.send("diag traderecovery"));
        if (!m.find()) throw new IllegalStateException("unexpected /diag traderecovery reply");
        return Integer.parseInt(m.group(1));
    }

    private static String latestRecoveryEvidence() {
        String[] lines = RconClient.send("diag traderecovery").split("\n");
        return lines[lines.length - 1];
    }
}
