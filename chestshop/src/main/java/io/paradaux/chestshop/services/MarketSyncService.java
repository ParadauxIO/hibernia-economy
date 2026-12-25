package io.paradaux.chestshop.services;

import io.paradaux.chestshop.model.CreatedShop;
import io.paradaux.chestshop.model.DestroyedShop;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Location;
import org.bukkit.block.Sign;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * Keeps the market sales tracker + live shop registry in sync with ChestShop activity, extracted
 * from {@code MarketListener} (chestshop/structure/0002): record a trade and upsert the shop
 * ({@link #onTransaction}), register/refresh a new shop ({@link #onShopCreated}), deactivate a
 * removed one ({@link #onShopDestroyed}), and recount stock on a manual restock
 * ({@link #onInventoryClose}). The first three are invoked directly by
 * {@code TransactionService}/{@code ShopService} at the MONITOR point of their pipelines;
 * {@link #onInventoryClose} backs the listener's only remaining Bukkit handler. All are fully
 * guarded — analytics must never disrupt a trade.
 */
public interface MarketSyncService {

    /** Record a completed trade and refresh the traded shop's stock in the market registry. */
    void onTransaction(Transaction event);

    /**
     * What a settled trade writes to the market, assembled on the main thread (it reads the sign,
     * the shop's inventory and the item) so the database write can run off it. {@code sale} still
     * lacks the ledger txn id and the tax actually collected; {@link #recordSale} completes it.
     * {@code shop} is {@code null} when the shop is not listed (a wildcard shop is hidden).
     */
    record SaleCapture(
            ChestShopSaleRecord sale,
            ChestShopShopRecord shop,
            Location sign,
            Integer stock,
            Integer capacity,
            boolean hiddenWildcard) {}

    /**
     * Classify the shop's owner for the market (ledger and firm reads). Reads no Bukkit state, so it
     * may run off the main thread. Returns {@code null} when the market is off or the owner can't be
     * resolved; a trade is never held up by analytics.
     */
    MarketService.Owner resolveOwner(PendingTransaction trade);

    /**
     * Assemble what {@link #recordSale} and {@link #publishShop} will write. Called once the goods
     * have left their source and before they reach their destination; the stock and capacity
     * captured are the shop's after the trade, so the goods of a sale to the shop are counted as
     * delivered. <b>Main thread only.</b> Returns {@code null} when there is nothing to record
     * (market off, no owner, no stock).
     */
    SaleCapture captureSale(Transaction trade, MarketService.Owner owner);

    /**
     * Write the sale, now that the money settled ({@code trade} carries the txn id and the tax).
     * A database write that reads no Bukkit state, so it may run off the main thread.
     */
    void recordSale(SaleCapture capture, Transaction trade);

    /** Upsert the traded shop's registry row and note the stock. <b>Main thread only.</b> */
    void publishShop(SaleCapture capture);

    /** Register (or refresh) a freshly-created shop in the market registry. */
    void onShopCreated(CreatedShop event);

    /** Mark a removed shop inactive in the market registry. */
    void onShopDestroyed(DestroyedShop event);

    /** Drop live state immediately. Validate the captured sign on the registry worker in write order. */
    void onSupportLost(org.bukkit.Location location, String[] lines, Runnable logRemoval);

    /** Recount stock for every shop sign connected to a closed container. */
    void onInventoryClose(InventoryHolder holder, Inventory inventory);

    void syncClosedInventory(java.util.List<Sign> signs, Inventory inventory);

    /**
     * Build a registry row from a live shop sign and upsert it (resync discovery, and making
     * sure a row exists before an owner toggle is written to it). Call on the main thread: it
     * copies the sign and container, then resolves and writes the row on the registry worker,
     * ordered before any registry mutation submitted after it (PAR-586).
     *
     * @return completes on the registry worker with {@code false} if the sign's item or owner
     *     can't be resolved, or the market is off
     */
    CompletableFuture<Boolean> registerShop(Sign sign);

    /** Register using the same front-side lines that the caller just validated on the main thread. */
    CompletableFuture<Boolean> registerShop(Sign sign, String[] lines);

    /**
     * Reconcile one sign position against the world after a block change that bypassed the
     * Bukkit events (WorldEdit): a valid shop sign standing there is (re-)registered, anything
     * else deactivates the row. Unloaded worlds/chunks are left untouched until resync can
     * inspect them; absence from memory is not evidence of deletion.
     */
    void onBlockReplaced(String world, int x, int y, int z);
}
