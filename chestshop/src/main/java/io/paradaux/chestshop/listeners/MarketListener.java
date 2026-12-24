package io.paradaux.chestshop.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.services.MarketSyncService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.InventoryHolder;

/**
 * Bukkit entrypoint that recounts market stock when a shop container is closed (a manual restock).
 * The market-sync business logic lives in {@link MarketSyncService} (chestshop/structure/0002); this
 * class stays a thin listener — the only remaining Bukkit handler after the trade/create/destroy
 * hooks moved to the service, which the trade and shop pipelines invoke directly.
 */
@Singleton
public class MarketListener implements Listener {

    private final MarketSyncService marketSync;
    private final io.paradaux.chestshop.services.ShopBlockService blocks;
    private final StockCounterListener counters;

    @Inject
    public MarketListener(
            MarketSyncService marketSync,
            io.paradaux.chestshop.services.ShopBlockService blocks,
            StockCounterListener counters) {
        this.blocks = blocks;
        this.counters = counters;
        this.marketSync = marketSync;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        var inventory = event.getInventory();
        if (!blocks.couldBeShopInventory(inventory)) return;
        InventoryHolder holder = io.paradaux.chestshop.utils.InventoryUtil.getHolder(inventory, false);
        if (!blocks.couldBeShopContainer(holder)) return;
        var signs = blocks.findConnectedShopSigns(holder, false);
        if (signs.isEmpty()) return;
        try {
            counters.update(signs, inventory);
        } finally {
            marketSync.syncClosedInventory(signs, inventory);
        }
    }
}
