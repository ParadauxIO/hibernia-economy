package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.DbGate;
import net.democracycraft.inttests.support.Inv;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.LedgerFaults;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Trades;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * ChestShop settles a trade in stages off the main thread (PAR-590): world checks on main, ledger
 * checks on a worker, the goods taken on main, money and the sale record on a worker, then the
 * goods delivered (or returned, or kept for staff) and the reactions on main.
 * These tests drive real client clicks and assert the end state exactly (balances, postings,
 * inventories, the {@code chestshop_sale} row), then park trades between stages with a
 * {@link DbGate} to prove the guards and failure paths that a fast, healthy database never shows.
 */
class AsyncTradeSettlementTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal STARTING = new BigDecimal("10000");
    private static final int QTY = 5;
    private static final int PRICE = 100;

    private static final String TRADE_UNDER_REVIEW = "the trade is under review";
    private static final String TRADE_IN_PROGRESS = "Another trade at this shop is still being processed";

    @AfterEach
    void resetTaxRate() {
        RconClient.send("diag chestshoptax 0");
    }

    // ------------------------------------------------------------------ the healthy path

    @Test
    void buySettlesExactlyOnceWithABalancedLedgerTransactionAndSaleRow() {
        String seller = Usernames.fresh("AsS"), buyer = Usernames.fresh("AsB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            int sellerAccount = Ledger.personalAccountId(s.getUuid()).orElseThrow();
            int buyerAccount = Ledger.personalAccountId(b.getUuid()).orElseThrow();
            long checkpoint = Ledger.transactionCheckpoint();

            shop.clickBuy(b, buyer);

            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo("10100");
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(QTY);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - QTY);

            assertThat(Ledger.initiatedTransactionCountAfter(b.getUuid(), checkpoint)).isEqualTo(1);
            Market.Sale sale = Market.waitForSaleForCustomer(b.getUuid(), TIMEOUT);
            assertThat(Market.saleIdsForCustomer(b.getUuid())).hasSize(1);
            assertThat(sale.direction()).isEqualTo("BUY");
            assertThat(sale.quantity()).isEqualTo(QTY);
            assertThat(sale.totalPrice()).isEqualByComparingTo("100");
            assertThat(sale.txnId()).as("the sale row links to its ledger transaction").isNotNull();
            assertBalanced(sale.txnId(), buyerAccount, new BigDecimal("-100"), sellerAccount, new BigDecimal("100"));
        }
    }

    @Test
    void sellSettlesExactlyOnceWithABalancedLedgerTransactionAndSaleRow() {
        String owner = Usernames.fresh("AsO"), client = Usernames.fresh("AsC");
        try (MockPlayer o = MockPlayer.connectLocal(owner);
                MockPlayer c = MockPlayer.connectLocal(client);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(o, c);
            shop.setupBuyShop(owner, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + owner);
            Inv.give(client, "DIRT", QTY);
            int ownerAccount = Ledger.personalAccountId(o.getUuid()).orElseThrow();
            int clientAccount = Ledger.personalAccountId(c.getUuid()).orElseThrow();
            long checkpoint = Ledger.transactionCheckpoint();

            shop.clickSell(c, client);

            assertThat(Ledger.personalBalance(c.getUuid()).orElseThrow()).isEqualByComparingTo("10100");
            assertThat(Ledger.personalBalance(o.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Inv.playerCount(client, "DIRT")).isZero();
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(QTY);

            Market.Sale sale = Market.waitForSaleForCustomer(c.getUuid(), TIMEOUT);
            assertThat(Market.saleIdsForCustomer(c.getUuid())).hasSize(1);
            assertThat(sale.direction()).isEqualTo("SELL");
            assertThat(sale.quantity()).isEqualTo(QTY);
            assertThat(sale.txnId()).isNotNull();
            assertBalanced(sale.txnId(), ownerAccount, new BigDecimal("-100"), clientAccount, new BigDecimal("100"));
            assertThat(Ledger.initiatedTransactionCountAfter(c.getUuid(), checkpoint)
                            + Ledger.initiatedTransactionCountAfter(o.getUuid(), checkpoint))
                    .as("one ledger transaction for the whole sale")
                    .isEqualTo(1);
        }
    }

    @Test
    void salesTaxIsStillCollectedByTheMoneyStage() {
        String seller = Usernames.fresh("AtS"), buyer = Usernames.fresh("AtB");
        BigDecimal govBefore = Ledger.governmentBalance("DCGovernment").orElse(BigDecimal.ZERO);
        RconClient.send("diag chestshoptax 10");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);

            shop.clickBuy(b, buyer);

            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo("10090");
            assertThat(Ledger.governmentBalance("DCGovernment").orElseThrow())
                    .isEqualByComparingTo(govBefore.add(new BigDecimal("10")));
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(QTY);
        }
    }

    // ------------------------------------------------------------------ the money leg gives no answer

    /**
     * The injected fault fails both ledger attempts without a result, so the payment has no known
     * outcome: the goods go to neither side and are recorded for staff, and the buyer is told.
     */
    @Test
    void aMoneyLegWithNoKnownOutcomeKeepsTheGoodsForStaffTellsTheBuyerAndMovesNoMoney() throws Exception {
        String seller = Usernames.fresh("AfS"), buyer = Usernames.fresh("AfB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            int buyerAccount = Ledger.personalAccountId(b.getUuid()).orElseThrow();
            int postings = Ledger.postingsCountForAccount(buyerAccount);
            long checkpoint = Ledger.transactionCheckpoint();
            int recoveryBefore = Trades.recoveryRows();

            try (AutoCloseable fault = LedgerFaults.rejectDebits(buyerAccount)) {
                shop.clickBuy(b, buyer);
            }

            assertThat(b.awaitMessageContaining(TRADE_UNDER_REVIEW, TIMEOUT)).contains(TRADE_UNDER_REVIEW);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).as("the shop gave the goods up").isEqualTo(stock - QTY);
            assertThat(Inv.playerCount(buyer, "DIRT")).as("the buyer was not given them").isZero();
            assertThat(Trades.recoveryRows()).as("the goods are on record for staff").isEqualTo(recoveryBefore + 1);
            assertThat(Trades.latestRecoveryEvidence())
                    .contains("SETTLEMENT_OUTCOME_UNKNOWN")
                    .contains("owed-to: UNDECIDED")
                    .contains(b.getUuid().toString());
            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.postingsCountForAccount(buyerAccount)).isEqualTo(postings);
            assertThat(Ledger.initiatedTransactionCountAfter(b.getUuid(), checkpoint)).isZero();
            assertThat(Market.saleCountForCustomer(b.getUuid())).as("no sale was recorded").isZero();
            assertThat(Trades.inFlight()).isZero();
        }
    }

    // ------------------------------------------------------------------ clicks queue; none is dropped

    /**
     * Clicks that arrive while an earlier trade is still in flight each become their own trade,
     * settled in click order (per player and per shop); nothing is silently dropped and nobody is
     * told the shop is busy. Written against the queueing semantics that follow PAR-590.
     */
    @Test
    void rapidRepeatClicksByOnePlayerAllSettleInOrderAsSeparateTrades() {
        String seller = Usernames.fresh("AdS"), buyer = Usernames.fresh("AdB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            int buyerAccount = Ledger.personalAccountId(b.getUuid()).orElseThrow();
            long checkpoint = Ledger.transactionCheckpoint();

            try (DbGate gate = DbGate.holdSettlement(buyerAccount)) {
                shop.startBuy(b, buyer);
                gate.awaitParked(TIMEOUT);
                // Past the click throttle, while the first trade is still parked mid-flight.
                shop.startBuyInPlace(b, buyer);
                shop.startBuyInPlace(b, buyer);
                b.sync(TIMEOUT);
                gate.release();
            }
            Trades.awaitSettled();

            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo("9700");
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo("10300");
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(3 * QTY);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - 3 * QTY);
            assertThat(Ledger.initiatedTransactionCountAfter(b.getUuid(), checkpoint)).isEqualTo(3);
            Market.waitForSaleCount(b.getUuid(), 3, TIMEOUT);
            assertThat(Market.saleIdsForCustomer(b.getUuid())).hasSize(3);
            assertThat(b.collectedMessages()).noneMatch(m -> m.contains(TRADE_IN_PROGRESS));
        }
    }

    @Test
    void twoPlayersAtTheSameShopSettleOneAfterTheOtherWithoutABusyMessage() {
        String seller = Usernames.fresh("AcS"), first = Usernames.fresh("Ac1"), second = Usernames.fresh("Ac2");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b1 = MockPlayer.connectLocal(first);
                MockPlayer b2 = MockPlayer.connectLocal(second);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b1, b2);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            int firstAccount = Ledger.personalAccountId(b1.getUuid()).orElseThrow();

            try (DbGate gate = DbGate.holdSettlement(firstAccount)) {
                shop.startBuy(b1, first);
                gate.awaitParked(TIMEOUT);
                shop.positionClicker(b2, second);
                shop.startBuyInPlace(b2, second);
                b2.sync(TIMEOUT);
                gate.release();
            }
            Trades.awaitSettled();

            assertThat(Ledger.personalBalance(b1.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(b2.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo("10200");
            assertThat(Inv.playerCount(first, "DIRT")).isEqualTo(QTY);
            assertThat(Inv.playerCount(second, "DIRT")).isEqualTo(QTY);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - 2 * QTY);
            assertThat(b2.collectedMessages()).noneMatch(m -> m.contains(TRADE_IN_PROGRESS));
        }
    }

    @Test
    void theLaterOfTwoQueuedBuyersGetsTheOutOfStockMessageWhenStockRunsOut() {
        String seller = Usernames.fresh("AoS"), first = Usernames.fresh("Ao1"), second = Usernames.fresh("Ao2");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b1 = MockPlayer.connectLocal(first);
                MockPlayer b2 = MockPlayer.connectLocal(second);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b1, b2);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            RconClient.send(String.format("item replace block %d %d %d container.0 with minecraft:dirt %d",
                    shop.chestPos().x(), shop.chestPos().y(), shop.chestPos().z(), QTY));
            int firstAccount = Ledger.personalAccountId(b1.getUuid()).orElseThrow();
            long checkpoint = Ledger.transactionCheckpoint();

            try (DbGate gate = DbGate.holdSettlement(firstAccount)) {
                shop.startBuy(b1, first);
                gate.awaitParked(TIMEOUT);
                shop.positionClicker(b2, second);
                shop.startBuyInPlace(b2, second);
                b2.sync(TIMEOUT);
                gate.release();
            }
            Trades.awaitSettled();

            assertThat(b2.awaitMessageContaining("out of stock", TIMEOUT)).contains("out of stock");
            assertThat(b2.collectedMessages()).noneMatch(m -> m.contains(TRADE_IN_PROGRESS));
            assertThat(Ledger.personalBalance(b1.getUuid()).orElseThrow()).isEqualByComparingTo("9900");
            assertThat(Ledger.personalBalance(b2.getUuid()).orElseThrow()).as("the later buyer paid nothing")
                    .isEqualByComparingTo(STARTING);
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo("10100");
            assertThat(Inv.playerCount(first, "DIRT")).isEqualTo(QTY);
            assertThat(Inv.playerCount(second, "DIRT")).isZero();
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isZero();
            assertThat(Ledger.initiatedTransactionCountAfter(b2.getUuid(), checkpoint)).isZero();
        }
    }

    // ------------------------------------------------------------------ the world changes between stages

    @Test
    void stockRemovedWhileTheLedgerIsBeingCheckedMovesNoMoneyAndNoGoods() {
        String seller = Usernames.fresh("AwS"), buyer = Usernames.fresh("AwB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            long checkpoint = Ledger.transactionCheckpoint();
            int buyerAccount = Ledger.personalAccountId(b.getUuid()).orElseThrow();
            int postings = Ledger.postingsCountForAccount(buyerAccount);

            try (DbGate gate = DbGate.holdBalanceReads()) {
                shop.startBuy(b, buyer);
                gate.awaitParked(TIMEOUT);
                assertThat(Trades.inFlight()).isEqualTo(1);
                assertThat(Inv.playerCount(buyer, "DIRT")).as("no goods have moved yet").isZero();

                // The world moves on while the ledger is being read: the shop is emptied.
                RconClient.send(String.format("data merge block %d %d %d {Items:[]}",
                        shop.chestPos().x(), shop.chestPos().y(), shop.chestPos().z()));
                assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isZero();
                gate.release();
            }
            Trades.awaitSettled();

            assertThat(b.awaitMessageContaining("out of stock", TIMEOUT)).contains("out of stock");
            assertThat(Inv.playerCount(buyer, "DIRT")).isZero();
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isZero();
            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.postingsCountForAccount(buyerAccount)).isEqualTo(postings);
            assertThat(Ledger.initiatedTransactionCountAfter(b.getUuid(), checkpoint)).isZero();
            assertThat(Market.saleCountForCustomer(b.getUuid())).isZero();
        }
    }

    // ------------------------------------------------------------------ partial fills

    @Test
    void partialFillLimitedByInventorySpaceChargesTheScaledPrice() {
        String seller = Usernames.fresh("ApS"), buyer = Usernames.fresh("ApB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + seller);
            int stock = Inv.chestCount(shop.chestPos(), "DIRT");
            // Every slot full of cobblestone except one stack of 61 dirt, which has room for exactly three more.
            Inv.fill(buyer);
            RconClient.send("item replace entity " + buyer + " container.0 with minecraft:dirt 61");
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(61);
            int room = 3;

            shop.clickBuy(b, buyer);

            BigDecimal cost = BigDecimal.valueOf((long) PRICE * room / QTY); // 3 * 20
            assertThat(Inv.playerCount(buyer, "DIRT")).isEqualTo(61 + room);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(stock - room);
            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING.subtract(cost));
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING.add(cost));
        }
    }

    @Test
    void partialSellLimitedByTheShopOwnersFundsPaysTheScaledPrice() {
        String owner = Usernames.fresh("AqO"), client = Usernames.fresh("AqC");
        try (MockPlayer o = MockPlayer.connectLocal(owner);
                MockPlayer c = MockPlayer.connectLocal(client);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(o, c);
            shop.setupBuyShop(owner, QTY, PRICE, "dirt");
            RconClient.send("diag warmname " + owner);
            Inv.give(client, "DIRT", QTY);
            // The owner can pay for three of the five items: 3 * 20 = 60.
            RconClient.send("eco set " + owner + " 60 confirm");
            Ledger.waitForPersonalBalance(o.getUuid(), new BigDecimal("60"), TIMEOUT);

            shop.clickSell(c, client);

            assertThat(Inv.playerCount(client, "DIRT")).isEqualTo(QTY - 3);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(3);
            assertThat(Ledger.personalBalance(o.getUuid()).orElseThrow()).isEqualByComparingTo("0");
            assertThat(Ledger.personalBalance(c.getUuid()).orElseThrow()).isEqualByComparingTo("10060");
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void awaitStarting(MockPlayer... players) {
        for (MockPlayer p : players) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
        }
    }

    /** The transaction has exactly the two expected legs and they cancel out. */
    private static void assertBalanced(long txnId, int debitedAccount, BigDecimal debit, int creditedAccount, BigDecimal credit) {
        List<Ledger.Posting> postings = Ledger.postingsOfTxn(txnId);
        assertThat(postings).hasSize(2);
        assertThat(postings.stream().map(Ledger.Posting::amount).reduce(BigDecimal.ZERO, BigDecimal::add))
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(postings).anySatisfy(p -> {
            assertThat(p.accountId()).isEqualTo(debitedAccount);
            assertThat(p.amount()).isEqualByComparingTo(debit);
        });
        assertThat(postings).anySatisfy(p -> {
            assertThat(p.accountId()).isEqualTo(creditedAccount);
            assertThat(p.amount()).isEqualByComparingTo(credit);
        });
    }

}
