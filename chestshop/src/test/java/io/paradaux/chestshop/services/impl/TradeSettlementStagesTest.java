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
import io.paradaux.chestshop.services.EconomyService.SettleResult;
import io.paradaux.chestshop.services.GoodsTransfer;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The goods leg, the money leg and the placement of the held goods in {@code TradeSettlement}, callable on their own. */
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
    void takeGoods_takesOnlyTheGoodsAndNeverTouchesTheLedger() {
        ItemStack[] held = {mock(ItemStack.class)};
        when(goods.take(trade)).thenReturn(held);

        assertThat(settlement.takeGoods(trade)).isSameAs(held);

        verifyNoInteractions(economy);
        verify(trade, never()).setCancelled(true);
    }

    @Test
    void takeGoods_aShortfallCancelsTheTradeAndMovesNoMoney() {
        when(goods.take(trade)).thenReturn(null);

        assertThat(settlement.takeGoods(trade)).isNull();

        verify(trade).setCancelled(true);
        verifyNoInteractions(economy);
    }

    @Test
    void settleMoney_settlesTheLedgerAndNothingElse() {
        when(economy.settle(any(), any(), any(), any())).thenReturn(SettleResult.SETTLED);

        assertThat(settlement.settleMoney(trade)).isEqualTo(SettleResult.SETTLED);

        verify(economy)
                .settle(
                        new BigDecimal("5"),
                        trade.getClient(),
                        trade.getOwnerAccount().getUuid(),
                        trade);
        verifyNoInteractions(goods);
    }

    @Test
    void settleMoney_reportsEachLedgerAnswerWithoutTouchingTheGoods() {
        // A refusal and an unknown outcome are different answers: only the first proves no money moved
        // (ADT-261). Neither of them moves any goods; the caller decides.
        when(economy.settle(any(), any(), any(), any()))
                .thenReturn(SettleResult.REFUSED)
                .thenReturn(SettleResult.UNKNOWN);

        assertThat(settlement.settleMoney(trade)).isEqualTo(SettleResult.REFUSED);
        assertThat(settlement.settleMoney(trade)).isEqualTo(SettleResult.UNKNOWN);

        verifyNoInteractions(goods);
    }

    @Test
    void deliverGoods_placesTheHeldGoodsWithoutCancellingTheTrade() {
        ItemStack[] held = {mock(ItemStack.class)};
        GoodsTransfer.Placement dropped = new GoodsTransfer.Placement(2, 0);
        when(goods.deliver(trade, held)).thenReturn(dropped);

        assertThat(settlement.deliverGoods(trade, held)).isEqualTo(dropped);

        verify(trade, never()).setCancelled(true);
    }

    @Test
    void returnGoods_cancelsTheTradeThenPutsTheHeldGoodsBack() {
        ItemStack[] held = {mock(ItemStack.class)};

        settlement.returnGoods(trade, held);

        var order = inOrder(trade, goods);
        order.verify(trade).setCancelled(true);
        order.verify(goods).giveBack(trade, held);
    }

    @Test
    void holdForReview_cancelsTheTradeAndRecordsTheGoodsWithoutPlacingThem() {
        ItemStack[] held = {mock(ItemStack.class)};

        settlement.holdForReview(trade, held);

        var order = inOrder(trade, goods);
        order.verify(trade).setCancelled(true);
        order.verify(goods).retainForReview(trade, held);
        verify(goods, never()).deliver(any(), any());
        verify(goods, never()).giveBack(any(), any());
    }

    @Test
    void execute_isTakeThenSettleThenGiveBackOnARefusal() {
        ItemStack[] held = {mock(ItemStack.class)};
        when(goods.take(trade)).thenReturn(held);
        when(economy.settle(any(), any(), any(), any())).thenReturn(SettleResult.REFUSED);

        settlement.execute(trade);

        var order = inOrder(goods, economy);
        order.verify(goods).take(trade);
        order.verify(economy).settle(any(), any(), any(), any());
        order.verify(goods).giveBack(trade, held);
    }
}
