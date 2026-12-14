package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.model.Transaction.TransactionType.BUY;
import static io.paradaux.chestshop.model.Transaction.TransactionType.SELL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A partial fill is sized by the ledger (what can be afforded) and by the world (what is in stock
 * and fits). A staged trade runs those halves at different times and on different threads, so each
 * half must read only its own side, and the two together must size the trade exactly as the single
 * pass does, without the price drifting by a cent each time it is re-derived.
 */
class PartialFillSplitTest extends ServerTest {

    private EconomyService economy;
    private PartialFillCalculatorImpl calc;
    private Player client;
    private Account owner;

    @BeforeEach
    void setUp() {
        ChestShopConfiguration config = TestConfigs.defaults();
        economy = mock(EconomyService.class);
        when(economy.isOwnerEconomicallyActive(org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(true);
        var materials = new MaterialServiceImpl(config);
        calc = new PartialFillCalculatorImpl(economy, new InventoryServiceImpl(config, materials), materials, config);
        client = server.addPlayer("Buyer");
        owner = new Account("Seller", "Seller", UUID.randomUUID());
    }

    private PendingTransaction buy(Inventory shop, int amount, String price) {
        return new PendingTransaction(
                shop,
                client.getInventory(),
                new ItemStack[] {new ItemStack(Material.STONE, amount)},
                new BigDecimal(price),
                client,
                owner,
                null,
                BUY,
                false);
    }

    private void balances(String clientBalance, String ownerBalance) {
        org.mockito.Mockito.doReturn(new BigDecimal(clientBalance))
                .when(economy)
                .getBalance(client.getUniqueId());
        org.mockito.Mockito.doReturn(new BigDecimal(ownerBalance)).when(economy).getBalance(owner.getUuid());
        org.mockito.Mockito.doAnswer(call -> {
                    BigDecimal balance = call.getArgument(0).equals(client.getUniqueId())
                            ? new BigDecimal(clientBalance)
                            : new BigDecimal(ownerBalance);
                    return balance.compareTo(call.getArgument(1)) >= 0;
                })
                .when(economy)
                .hasFunds(any(), any());
    }

    @Test
    void theLedgerHalfOfABuyLeavesTheWorldAloneWhenTheBuyerCanAfford() {
        balances("100", "0");
        Inventory shop = chestWith(27, new ItemStack(Material.STONE, 4));
        PendingTransaction ctx = buy(shop, 4, "40");

        calc.adjustBuyEconomy(ctx);

        assertThat(ctx.isCancelled()).isFalse();
        assertThat(ctx.getExactPrice()).isEqualByComparingTo("40");
        assertThat(shop.getContents()[0].getAmount()).isEqualTo(4);
    }

    @Test
    void theWorldHalfOfABuyNeverAsksTheLedger() {
        balances("0", "0"); // broke, but the world half must not know
        Inventory shop = chestWith(27, new ItemStack(Material.STONE, 2));
        PendingTransaction ctx = buy(shop, 4, "40");

        calc.adjustBuyWorld(ctx);

        assertThat(ctx.getStock()[0].getAmount()).isEqualTo(2);
        assertThat(ctx.getExactPrice()).isEqualByComparingTo("20");
        verifyNoInteractions(economy);
    }

    @Test
    void theLedgerHalfScalesABuyToWhatTheBuyerCanAffordAndCancelsWhenNothingIs() {
        balances("25", "0");
        PendingTransaction ctx = buy(chestWith(27, new ItemStack(Material.STONE, 4)), 4, "40");
        calc.adjustBuyEconomy(ctx);
        assertThat(ctx.getStock()[0].getAmount()).isEqualTo(2);
        assertThat(ctx.getExactPrice()).isEqualByComparingTo("20");

        balances("5", "0");
        PendingTransaction broke = buy(chestWith(27, new ItemStack(Material.STONE, 4)), 4, "40");
        calc.adjustBuyEconomy(broke);
        assertThat(broke.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY);
    }

    @Test
    void theTwoHalvesInEitherOrderSizeABuyLikeTheSinglePass() {
        balances("25", "0"); // can afford 2 of 4
        PendingTransaction single = buy(chestWith(27, new ItemStack(Material.STONE, 1)), 4, "40");
        calc.adjustBuy(single);
        PendingTransaction worldFirst = buy(chestWith(27, new ItemStack(Material.STONE, 1)), 4, "40");
        calc.adjustBuyWorld(worldFirst);
        calc.adjustBuyEconomy(worldFirst);
        PendingTransaction ledgerFirst = buy(chestWith(27, new ItemStack(Material.STONE, 1)), 4, "40");
        calc.adjustBuyEconomy(ledgerFirst);
        calc.adjustBuyWorld(ledgerFirst);

        for (PendingTransaction ctx : new PendingTransaction[] {single, worldFirst, ledgerFirst}) {
            assertThat(ctx.isCancelled()).isFalse();
            assertThat(ctx.getStock()[0].getAmount()).isEqualTo(1);
            assertThat(ctx.getExactPrice()).isEqualByComparingTo("10");
        }
    }

    @Test
    void theTwoHalvesInEitherOrderSizeASellLikeTheSinglePass() {
        balances("0", "25"); // the shop can afford 2 of 4
        for (int order = 0; order < 3; order++) {
            client.getInventory().clear();
            client.getInventory().addItem(new ItemStack(Material.STONE, 3));
            PendingTransaction ctx = new PendingTransaction(
                    chest(27),
                    client.getInventory(),
                    new ItemStack[] {new ItemStack(Material.STONE, 4)},
                    new BigDecimal("40"),
                    client,
                    owner,
                    null,
                    SELL,
                    false);
            switch (order) {
                case 0 -> calc.adjustSell(ctx);
                case 1 -> {
                    calc.adjustSellWorld(ctx);
                    calc.adjustSellEconomy(ctx);
                }
                default -> {
                    calc.adjustSellEconomy(ctx);
                    calc.adjustSellWorld(ctx);
                }
            }
            assertThat(ctx.isCancelled()).as("order " + order).isFalse();
            assertThat(ctx.getStock()[0].getAmount()).as("order " + order).isEqualTo(2);
            assertThat(ctx.getExactPrice()).as("order " + order).isEqualByComparingTo("20");
        }
    }

    @Test
    void theHalvesScaleFromOneUnitPriceSoARepeatedPassNeverDriftsByACent() {
        // 10.00 for 3 items is 3.3333... each. Afford 2 -> 6.67. Then only 1 is in stock: that must
        // be 3.33 from the unit price, not 3.34 from re-dividing the rounded 6.67.
        balances("7", "0");
        PendingTransaction ctx = buy(chestWith(27, new ItemStack(Material.STONE, 1)), 3, "10.00");

        calc.adjustBuyEconomy(ctx);
        assertThat(ctx.getExactPrice()).isEqualByComparingTo("6.67");
        calc.adjustBuyWorld(ctx);

        assertThat(ctx.getStock()[0].getAmount()).isEqualTo(1);
        assertThat(ctx.getExactPrice()).isEqualByComparingTo("3.33");
    }

    @Test
    void aTradeWithNothingToSizeIsLeftAloneByEveryHalf() {
        balances("0", "0");
        PendingTransaction emptyBuy = new PendingTransaction(
                chest(27),
                client.getInventory(),
                new ItemStack[0],
                new BigDecimal("40"),
                client,
                owner,
                null,
                BUY,
                false);
        PendingTransaction emptySell = new PendingTransaction(
                chest(27),
                client.getInventory(),
                new ItemStack[0],
                new BigDecimal("40"),
                client,
                owner,
                null,
                SELL,
                false);

        calc.adjustBuyEconomy(emptyBuy);
        calc.adjustBuyWorld(emptyBuy);
        calc.adjustSellEconomy(emptySell);
        calc.adjustSellWorld(emptySell);

        assertThat(emptyBuy.isCancelled()).isFalse();
        assertThat(emptySell.isCancelled()).isFalse();
        verifyNoInteractions(economy);
    }

    @Test
    void theHalvesOfTheOtherDirectionAreNoOps() {
        balances("0", "0");
        PendingTransaction aBuy = buy(chest(27), 4, "40");

        calc.adjustSellEconomy(aBuy);
        calc.adjustSellWorld(aBuy);

        assertThat(aBuy.isCancelled()).isFalse();
        assertThat(aBuy.getExactPrice()).isEqualByComparingTo("40");
    }

    @Test
    void reRunningTheWorldHalfAfterTheStockShrankOnlyEverScalesDown() {
        balances("100", "0");
        Inventory shop = chestWith(27, new ItemStack(Material.STONE, 4));
        PendingTransaction ctx = buy(shop, 4, "40");
        calc.adjustBuyWorld(ctx);
        assertThat(ctx.getStock()[0].getAmount()).isEqualTo(4);

        shop.clear();
        shop.addItem(new ItemStack(Material.STONE, 3)); // someone bought one while the ledger was read
        calc.adjustBuyWorld(ctx);

        assertThat(ctx.getStock()[0].getAmount()).isEqualTo(3);
        assertThat(ctx.getExactPrice()).isEqualByComparingTo("30");
    }

    private PendingTransaction sell(Inventory shop, int amount, String price, boolean unlimited) {
        return new PendingTransaction(
                shop,
                client.getInventory(),
                new ItemStack[] {new ItemStack(Material.STONE, amount)},
                new BigDecimal(price),
                client,
                owner,
                null,
                SELL,
                unlimited);
    }

    @Test
    void aTradeAnEarlierCheckAlreadyCancelledIsLeftExactlyAsItWasByEveryHalf() {
        balances("100", "100");
        PendingTransaction aBuy = buy(chestWith(27, new ItemStack(Material.STONE, 1)), 4, "40");
        PendingTransaction aSell = sell(chest(27), 4, "40", false);
        aBuy.setCancelled(TransactionOutcome.INVALID_SHOP);
        aSell.setCancelled(TransactionOutcome.INVALID_SHOP);

        calc.adjustBuyEconomy(aBuy);
        calc.adjustBuyWorld(aBuy);
        calc.adjustBuy(aBuy);
        calc.adjustSellEconomy(aSell);
        calc.adjustSellWorld(aSell);
        calc.adjustSell(aSell);

        assertThat(aBuy.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        assertThat(aSell.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        assertThat(aBuy.getStock()[0].getAmount()).isEqualTo(4);
        assertThat(aSell.getStock()[0].getAmount()).isEqualTo(4);
        assertThat(aBuy.getExactPrice()).isEqualByComparingTo("40");
        assertThat(aSell.getExactPrice()).isEqualByComparingTo("40");
        verifyNoInteractions(economy);
    }

    @Test
    void theLedgerHalfScalesASellToWhatTheShopCanAffordAndCancelsWhenItCanAffordNothing() {
        balances("0", "25");
        PendingTransaction affordsHalf = sell(chest(27), 4, "40", false);
        calc.adjustSellEconomy(affordsHalf);
        assertThat(affordsHalf.getStock()[0].getAmount()).isEqualTo(2);
        assertThat(affordsHalf.getExactPrice()).isEqualByComparingTo("20");

        balances("0", "5");
        PendingTransaction broke = sell(chest(27), 4, "40", false);
        calc.adjustSellEconomy(broke);
        assertThat(broke.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_HAVE_ENOUGH_MONEY);
    }

    @Test
    void anUnlimitedAdminShopIsNeverSizedByItsOwnBalance() {
        balances("0", "0");
        when(economy.isOwnerEconomicallyActive(true)).thenReturn(false);
        PendingTransaction ctx = sell(null, 4, "40", true);

        calc.adjustSellEconomy(ctx);

        assertThat(ctx.isCancelled()).isFalse();
        assertThat(ctx.getStock()[0].getAmount()).isEqualTo(4);
    }

    @Test
    void theWorldHalfOfASellScalesToTheClientsStockAndTheShopsSpace() {
        balances("0", "0");
        client.getInventory().addItem(new ItemStack(Material.STONE, 3));
        PendingTransaction short_ = sell(chest(27), 4, "40", false);
        calc.adjustSellWorld(short_);
        assertThat(short_.getStock()[0].getAmount()).isEqualTo(3);
        assertThat(short_.getExactPrice()).isEqualByComparingTo("30");

        PendingTransaction none = sell(chest(27), 4, "40", false);
        client.getInventory().clear();
        calc.adjustSellWorld(none);
        assertThat(none.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_STOCK_IN_INVENTORY);

        client.getInventory().addItem(new ItemStack(Material.STONE, 4));
        Inventory nearlyFull = server.createInventory(null, 9);
        for (int i = 0; i < 9; i++) nearlyFull.setItem(i, new ItemStack(Material.DIRT, 64));
        nearlyFull.setItem(0, new ItemStack(Material.STONE, 63));
        PendingTransaction oneFits = sell(nearlyFull, 4, "40", false);
        calc.adjustSellWorld(oneFits);
        assertThat(oneFits.getStock()[0].getAmount()).isEqualTo(1);
        assertThat(oneFits.getExactPrice()).isEqualByComparingTo("10");

        Inventory full = server.createInventory(null, 9);
        for (int i = 0; i < 9; i++) full.setItem(i, new ItemStack(Material.DIRT, 64));
        PendingTransaction noRoom = sell(full, 4, "40", false);
        calc.adjustSellWorld(noRoom);
        assertThat(noRoom.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
        verifyNoInteractions(economy);
    }

    @Test
    void anUnlimitedShopHasNoChestSpaceOrStockToSizeAgainst() {
        balances("0", "0");
        client.getInventory().addItem(new ItemStack(Material.STONE, 4));
        PendingTransaction sellToUnlimited = sell(null, 4, "40", true);
        calc.adjustSellWorld(sellToUnlimited);
        assertThat(sellToUnlimited.isCancelled()).isFalse();
        assertThat(sellToUnlimited.getStock()[0].getAmount()).isEqualTo(4);

        PendingTransaction buyFromUnlimited = new PendingTransaction(
                null,
                client.getInventory(),
                new ItemStack[] {new ItemStack(Material.STONE, 4)},
                new BigDecimal("40"),
                client,
                owner,
                null,
                BUY,
                true);
        calc.adjustBuyWorld(buyFromUnlimited);
        assertThat(buyFromUnlimited.isCancelled()).isFalse();
        assertThat(buyFromUnlimited.getStock()[0].getAmount()).isEqualTo(4);
    }

    @Test
    void theWorldHalfOfABuyCancelsWhenTheShopHasNoStockOrTheBuyerHasNoRoom() {
        balances("100", "0");
        PendingTransaction outOfStock = buy(chest(27), 4, "40");
        calc.adjustBuyWorld(outOfStock);
        assertThat(outOfStock.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST);

        for (int i = 0; i < 36; i++) client.getInventory().setItem(i, new ItemStack(Material.DIRT, 64));
        PendingTransaction noRoom = buy(chestWith(27, new ItemStack(Material.STONE, 4)), 4, "40");
        calc.adjustBuyWorld(noRoom);
        assertThat(noRoom.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_SPACE_IN_INVENTORY);
    }
}
