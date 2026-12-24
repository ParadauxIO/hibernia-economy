package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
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
 * A buyer who quits while their trade's money leg is in flight (PAR-590). The shop has given the
 * goods up and the trade holds them, out of both inventories, until the ledger answers. The buyer
 * is not there to receive them when it does, so they are recorded for staff: owed to the buyer if
 * the money settled, undecided if the ledger gave no answer. Goods are neither duplicated nor
 * lost, and nothing is written into the inventory the buyer left with.
 */
class AsyncTradeDisconnectTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal STARTING = new BigDecimal("10000");
    private static final int QTY = 5;
    private static final int PRICE = 100;

    @Test
    void buyerQuittingDuringTheMoneyLegPaysOnceAndIsOwedTheGoodsOnRecord() {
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
            int recoveryBefore = Trades.recoveryRows();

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
            assertThat(Trades.recoveryRows()).as("the undelivered goods are on record").isEqualTo(recoveryBefore + 1);
            assertThat(Trades.latestRecoveryEvidence())
                    .contains("GOODS_NOT_DELIVERED_AFTER_SETTLEMENT")
                    .contains("owed-to: CLIENT")
                    .contains(buyerId.toString());

            // The goods were not put into the inventory the buyer left with: staff hand them over.
            try (MockPlayer back = MockPlayer.connectLocal(buyer)) {
                Barrier.settle(back);
                assertThat(Inv.playerCount(buyer, "DIRT")).isZero();
                assertThat(Ledger.personalBalance(back.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            }
        }
    }

    @Test
    void buyerQuittingBeforeAMoneyLegWithNoKnownOutcomeIsRecordedForStaffAndNoInventoryIsTouched() throws Exception {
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
            int recoveryBefore = Trades.recoveryRows();

            // The gate is installed first so it parks the debit; the fault then rejects it.
            try (DbGate gate = DbGate.holdSettlement(buyerAccount);
                    AutoCloseable fault = LedgerFaults.rejectDebits(buyerAccount)) {
                shop.startBuy(b, buyer);
                gate.awaitParked(TIMEOUT);
                b.close();
                awaitOffline(buyer);
                gate.release();
                Await.until("the failed trade to be recorded for staff", Trades::inFlight, n -> n == 0, TIMEOUT);
                Await.until("a trade_recovery row", Trades::recoveryRows,
                        n -> n == recoveryBefore + 1, TIMEOUT);
            }

            assertThat(Ledger.personalBalance(buyerId).orElseThrow()).as("no money moved").isEqualByComparingTo(STARTING);
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.postingsCountForAccount(buyerAccount)).isEqualTo(postings);
            assertThat(Ledger.initiatedTransactionCountAfter(buyerId, checkpoint)).isZero();
            assertThat(Market.saleCountForCustomer(buyerId)).isZero();
            assertThat(Trades.latestRecoveryEvidence()).contains("player:").contains(buyerId.toString())
                    .contains("direction: BUY").contains("100")
                    .contains("SETTLEMENT_OUTCOME_UNKNOWN").contains("owed-to: UNDECIDED");

            // Goods are conserved: the shop gave them up, the buyer was not given them, and the
            // record holds them; none are duplicated back into the chest or into the saved inventory.
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - QTY);
            try (MockPlayer back = MockPlayer.connectLocal(buyer)) {
                Barrier.settle(back);
                assertThat(Inv.playerCount(buyer, "DIRT")).isZero();
            }
        }
    }

    private static void awaitOffline(String name) {
        Await.until(name + " to be offline", () -> Perms.check(name, "chestshop.find"), "offline"::equals, TIMEOUT);
    }

}
