package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.GoodsTransfer;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The goods leg, the money leg and the reversal of {@code TradeSettlement}, callable on their own. */
class TradeSettlementStagesTest {

    private EconomyService economy;
    private GoodsTransfer goods;
    private TradeSettlementImpl settlement;
    private Transaction trade;
    private Inventory owner;
    private Inventory client;
    private final ItemStack[] stock = new ItemStack[] {mock(ItemStack.class)};

    @BeforeEach
    void setUp() {
        economy = mock(EconomyService.class);
        goods = mock(GoodsTransfer.class);
        settlement = new TradeSettlementImpl(economy, goods);
        owner = mock(Inventory.class);
        client = mock(Inventory.class);
        trade = mock(Transaction.class);
        when(trade.getTransactionType()).thenReturn(Transaction.TransactionType.BUY);
        when(trade.getOwnerInventory()).thenReturn(owner);
        when(trade.getClientInventory()).thenReturn(client);
        when(trade.getStock()).thenReturn(stock);
        when(trade.getExactPrice()).thenReturn(new BigDecimal("5"));
        io.paradaux.chestshop.model.Account account =
                new io.paradaux.chestshop.model.Account("Alice", "Alice", UUID.randomUUID());
        when(trade.getOwnerAccount()).thenReturn(account);
        when(trade.getClient()).thenReturn(mock(Player.class));
    }

    @Test
    void moveGoods_movesOnlyTheGoodsAndNeverTouchesTheLedger() {
        when(goods.transfer(owner, client, stock)).thenReturn(true);

        assertThat(settlement.moveGoods(trade)).isTrue();

        verifyNoInteractions(economy);
        verify(trade, never()).setCancelled(true);
    }

    @Test
    void moveGoods_aShortfallCancelsTheTradeAndMovesNoMoney() {
        when(goods.transfer(owner, client, stock)).thenReturn(false);

        assertThat(settlement.moveGoods(trade)).isFalse();

        verify(trade).setCancelled(true);
        verifyNoInteractions(economy);
    }

    @Test
    void settleMoney_settlesTheLedgerAndNothingElse() {
        when(economy.settle(any(), any(), any(), any())).thenReturn(true);

        assertThat(settlement.settleMoney(trade)).isTrue();

        verify(economy)
                .settle(
                        new BigDecimal("5"),
                        trade.getClient(),
                        trade.getOwnerAccount().getUuid(),
                        trade);
        verifyNoInteractions(goods);
    }

    @Test
    void settleMoney_reportsALedgerFailureWithoutReversingAnything() {
        when(economy.settle(any(), any(), any(), any())).thenReturn(false);

        assertThat(settlement.settleMoney(trade)).isFalse();

        verifyNoInteractions(goods);
    }

    @Test
    void reverseGoods_cancelsTheTradeThenPutsTheGoodsBack() {
        settlement.reverseGoods(trade);

        var order = inOrder(trade, goods);
        order.verify(trade).setCancelled(true);
        order.verify(goods).reverse(trade);
    }

    @Test
    void execute_isStillMoveThenSettleThenReverseOnFailure() {
        when(goods.transfer(owner, client, stock)).thenReturn(true);
        when(economy.settle(any(), any(), any(), any())).thenReturn(false);

        settlement.execute(trade);

        var order = inOrder(goods, economy);
        order.verify(goods).transfer(owner, client, stock);
        order.verify(economy).settle(any(), any(), any(), any());
        order.verify(goods).reverse(trade);
    }
}
