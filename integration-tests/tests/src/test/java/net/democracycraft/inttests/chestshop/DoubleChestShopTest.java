package net.democracycraft.inttests.chestshop;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.mockclient.BlockPos;
import io.paradaux.mockclient.MockPlayer;
import java.math.BigDecimal;
import java.time.Duration;
import net.democracycraft.inttests.support.ChestShopFixture;
import net.democracycraft.inttests.support.DbGate;
import net.democracycraft.inttests.support.Inv;
import net.democracycraft.inttests.support.Ledger;
import net.democracycraft.inttests.support.Market;
import net.democracycraft.inttests.support.RconClient;
import net.democracycraft.inttests.support.Trades;
import net.democracycraft.inttests.support.Usernames;
import org.junit.jupiter.api.Test;

/**
 * Shops backed by a double chest (PAR-600). The server builds a new combined inventory for a
 * double chest on every read, so the check that the shop is unchanged before goods move must
 * compare the two halves. These tests trade against stock and space that only the second half
 * holds, and swap a half mid-trade to prove that the trade is still refused.
 */
class DoubleChestShopTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final BigDecimal STARTING = new BigDecimal("10000");
    private static final int QTY = 5;
    private static final int PRICE = 100;

    @Test
    void buyTakesStockThatOnlyTheOtherHalfHolds() {
        String seller = Usernames.fresh("DcS"), buyer = Usernames.fresh("DcB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            shop.extendToDoubleChest("dirt", QTY);
            // Move the stock out of the half under the sign and into the other half.
            emptyHalf(shop.chestPos());
            stockHalf(shop.otherHalfPos(), "dirt", 3 * QTY);
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).as("both halves together").isEqualTo(3 * QTY);

            shop.clickBuy(b, buyer);

            Ledger.waitForPersonalBalance(b.getUuid(), STARTING.subtract(BigDecimal.valueOf(PRICE)), TIMEOUT);
            Ledger.waitForPersonalBalance(s.getUuid(), STARTING.add(BigDecimal.valueOf(PRICE)), TIMEOUT);
            Inv.waitForPlayerCount(buyer, "DIRT", QTY, TIMEOUT);
            Inv.waitForChestCount(shop.chestPos(), "DIRT", 2 * QTY, TIMEOUT);
            assertThat(Market.waitForSaleForCustomer(b.getUuid(), TIMEOUT).quantity()).isEqualTo(QTY);
        }
    }

    @Test
    void sellFillsTheOtherHalfWhenTheHalfUnderTheSignIsFull() {
        String owner = Usernames.fresh("DcO"), client = Usernames.fresh("DcC");
        try (MockPlayer o = MockPlayer.connectLocal(owner);
                MockPlayer c = MockPlayer.connectLocal(client);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(o, c);
            shop.setupBuyShop(owner, QTY, PRICE, "dirt");
            shop.extendToDoubleChest("cobblestone", 64);
            // Leave no room in the half under the sign: every one of its slots holds a full stack.
            shop.fillChestWith("cobblestone");
            Inv.give(client, "DIRT", QTY);

            shop.clickSell(c, client);

            Ledger.waitForPersonalBalance(c.getUuid(), STARTING.add(BigDecimal.valueOf(PRICE)), TIMEOUT);
            Ledger.waitForPersonalBalance(o.getUuid(), STARTING.subtract(BigDecimal.valueOf(PRICE)), TIMEOUT);
            Inv.waitForPlayerCount(client, "DIRT", 0, TIMEOUT);
            Inv.waitForChestCount(shop.otherHalfPos(), "DIRT", QTY, TIMEOUT);
        }
    }

    @Test
    void replacingAHalfWhileTheLedgerIsCheckedRefusesTheTradeAndMovesNothing() {
        String seller = Usernames.fresh("DrS"), buyer = Usernames.fresh("DrB");
        try (MockPlayer s = MockPlayer.connectLocal(seller);
                MockPlayer b = MockPlayer.connectLocal(buyer);
                ChestShopFixture shop = ChestShopFixture.create()) {
            awaitStarting(s, b);
            shop.setupSellShop(seller, QTY, PRICE, "dirt");
            shop.extendToDoubleChest("dirt", 3 * QTY);
            RconClient.send("diag warmname " + seller);
            long checkpoint = Ledger.transactionCheckpoint();

            try (DbGate gate = DbGate.holdBalanceReads()) {
                shop.startBuy(b, buyer);
                gate.awaitParked(TIMEOUT);
                assertThat(Trades.inFlight()).isEqualTo(1);

                // Break the other half and build the double chest again, with the same stock.
                BlockPos other = shop.otherHalfPos();
                RconClient.send(String.format("setblock %d %d %d minecraft:air", other.x(), other.y(), other.z()));
                shop.extendToDoubleChest("dirt", 3 * QTY);
                assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(3 * QTY);
                gate.release();
            }
            Trades.awaitSettled();

            assertThat(b.awaitMessageContaining("The shop cannot be used!", TIMEOUT))
                    .contains("The shop cannot be used!");
            assertThat(Inv.playerCount(buyer, "DIRT")).isZero();
            assertThat(Inv.chestCount(shop.chestPos(), "DIRT")).isEqualTo(3 * QTY);
            assertThat(Ledger.personalBalance(b.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.personalBalance(s.getUuid()).orElseThrow()).isEqualByComparingTo(STARTING);
            assertThat(Ledger.initiatedTransactionCountAfter(b.getUuid(), checkpoint)).isZero();
            assertThat(Market.saleCountForCustomer(b.getUuid())).isZero();
        }
    }

    private static void awaitStarting(MockPlayer... players) {
        for (MockPlayer p : players) {
            Ledger.waitForPersonalBalance(p.getUuid(), STARTING, TIMEOUT);
        }
    }

    private static void emptyHalf(BlockPos half) {
        RconClient.send(String.format("data merge block %d %d %d {Items:[]}", half.x(), half.y(), half.z()));
    }

    private static void stockHalf(BlockPos half, String material, int count) {
        RconClient.send(String.format("item replace block %d %d %d container.0 with minecraft:%s %d",
                half.x(), half.y(), half.z(), material, count));
    }
}
