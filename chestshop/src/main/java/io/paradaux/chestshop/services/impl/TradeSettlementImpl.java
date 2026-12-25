package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.EconomyService.SettleResult;
import io.paradaux.chestshop.services.GoodsTransfer;
import io.paradaux.chestshop.services.GoodsTransfer.Placement;
import io.paradaux.chestshop.services.TradeSettlement;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.inventory.ItemStack;

/**
 * The settlement of a validated trade: take the goods out of their source, settle the single
 * buyer→seller money leg, then deliver the goods if the money moved, give them back if the ledger
 * refused it, or hold them for staff if its outcome is unknown. Extracted from TransactionServiceImpl
 * (chestshop/structure/0001); the goods mechanics live in {@link GoodsTransfer}.
 */
@Singleton
@Slf4j
public class TradeSettlementImpl implements TradeSettlement {

    private final EconomyService economy;
    private final GoodsTransfer goodsTransfer;

    @Inject
    TradeSettlementImpl(EconomyService economy, GoodsTransfer goodsTransfer) {
        this.economy = economy;
        this.goodsTransfer = goodsTransfer;
    }

    @Override
    public void execute(Transaction event) {
        ItemStack[] held = takeGoods(event);
        if (held == null) {
            return;
        }
        SettleResult outcome;
        try {
            outcome = settleMoney(event);
        } catch (RuntimeException failure) {
            // The ledger call reports a failure by its result; anything thrown past it says nothing
            // about whether the money moved, so the goods are neither delivered nor returned.
            log.error("ChestShop trade failed while settling the money", failure);
            outcome = SettleResult.UNKNOWN;
        }
        switch (outcome) {
            case SETTLED -> deliverGoods(event, held);
            case REFUSED -> returnGoods(event, held);
            default -> holdForReview(event, held);
        }
    }

    @Override
    public ItemStack[] takeGoods(Transaction event) {
        ItemStack[] held = goodsTransfer.take(event);
        if (held == null) {
            cancelOnShortfall(event);
        }
        return held;
    }

    @Override
    public SettleResult settleMoney(Transaction event) {
        return economy.settle(
                event.getExactPrice(),
                event.getClient(),
                event.getOwnerAccount().getUuid(),
                event);
    }

    @Override
    public Placement deliverGoods(Transaction event, ItemStack[] held) {
        return goodsTransfer.deliver(event, held);
    }

    @Override
    public Placement returnGoods(Transaction event, ItemStack[] held) {
        event.setCancelled(true);
        return goodsTransfer.giveBack(event, held);
    }

    @Override
    public void holdForReview(Transaction event, ItemStack[] held) {
        event.setCancelled(true);
        goodsTransfer.retainForReview(event, held);
    }

    private static void cancelOnShortfall(Transaction event) {
        event.setCancelled(true);
        log.error("Aborted a ChestShop transaction at "
                + (event.getSign() != null ? event.getSign().getLocation() : "<unknown location>")
                + ": the goods could not be taken in full, so no money was moved and the source "
                + "inventory was left untouched. This should not normally happen — the "
                + "PreTransaction checks validate stock and space beforehand.");
    }
}
