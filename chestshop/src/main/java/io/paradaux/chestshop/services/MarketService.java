package io.paradaux.chestshop.services;

import io.paradaux.business.api.BusinessApi;
import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.ShopQueryApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.bukkit.block.Sign;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * ChestShop's market-analytics boundary: holds the optional Treasury {@link MarketApi} (writes the
 * sales tracker + live shop registry to the shared economy DB), {@link ShopQueryApi} (the
 * {@code /find} read side), and {@link TreasuryApi}/{@link BusinessApi} (owner classification),
 * resolved from the Bukkit ServicesManager at enable; and builds the MarketApi DTOs from ChestShop
 * data (owner classification + custom-aware item identity). Merged the former static
 * {@code MarketHook} + the {@code MarketRecords} DTO builder (PAR-316). Inert when the MarketApi
 * isn't present.
 */
public interface MarketService {

    /** Resolve the Treasury market APIs from the ServicesManager (called at enable). */
    void init();

    /** True when both the MarketApi (writes) and TreasuryApi (account classification) are available. */
    boolean enabled();

    /** True when the ShopQueryApi (the {@code /find} read side) is available. */
    boolean searchEnabled();

    /**
     * Registry mutations enqueue immutable snapshots in FIFO order. Sale event dispatch remains
     * synchronous; explicit imports wait for persistence and propagate errors. Async readers that
     * need read-after-write consistency must call {@link #awaitWrites()} first.
     */
    MarketApi market();

    /**
     * Resolve a registry row off the main thread and upsert it in FIFO order with the other
     * registry mutations (PAR-586). {@code resolve} runs on the registry worker and may read the
     * database; it must not touch live Bukkit state. Completes with whether a row was written.
     */
    CompletableFuture<Boolean> upsertResolved(Supplier<ChestShopShopRecord> resolve);

    /** Wait for preceding registry mutations, from an asynchronous reader only. */
    void awaitWrites();

    /**
     * As {@link #awaitWrites()} but gives up after {@code timeoutMillis}; returns whether the
     * preceding writes had finished. A reader that times out proceeds on slightly old data.
     */
    boolean awaitWrites(long timeoutMillis);

    /** Drain registry mutations at plugin shutdown. */
    void close();

    ShopQueryApi shopQuery();

    TreasuryApi treasury();

    BusinessApi business();

    /**
     * The registry key a shop with this item would be stored under. Read-only: it never stores an item
     * code. Used to compare a sign's item with what the registry holds.
     */
    String itemKeyOf(ItemStack item);

    /**
     * While held, registry upserts built from a sign or inventory are skipped and shop discovery
     * waits, so the stored item keys stay as they were until the item audit has read them (ADT-265).
     */
    void holdShopWrites(boolean hold);

    /** Whether {@link #holdShopWrites} is in effect. */
    boolean shopWritesHeld();

    /** A shop's owning account, classified as personal / business firm / government / admin. */
    record Owner(Integer accountId, String type, Integer firmId, UUID ownerUuid, boolean admin) {}

    /** Resolve the shop's owning account from the ChestShop owner-account UUID. */
    Owner ownerFromUuid(UUID ownerUuid, boolean adminShop);

    /** The stock of {@code item} in {@code inventory} (0 if none / no inventory). */
    int stockOf(ItemStack item, Inventory inventory);

    InventoryService.Stock measure(ItemStack item, Inventory inventory);

    /** Remaining free space for the item in the container; {@code null} if unknown (no inventory). */
    Integer capacityOf(ItemStack item, Inventory inventory);

    /** As {@link #stockOf(ItemStack, Inventory)} on a main-thread copy; safe on a worker. */
    int stockIn(ItemStack item, InventorySnapshot inventory);

    /** As {@link #capacityOf(ItemStack, Inventory)} on a main-thread copy; safe on a worker. */
    Integer capacityIn(ItemStack item, InventorySnapshot inventory);

    /** Build a sale record DTO for the markets DB. */
    ChestShopSaleRecord sale(
            Sign sign,
            ItemStack item,
            int quantity,
            UUID customer,
            Owner owner,
            BigDecimal total,
            BigDecimal tax,
            String direction,
            Integer shopStock,
            Long txnId);

    /** Build a shop record DTO for the live shop registry. */
    ChestShopShopRecord shop(Sign sign, ItemStack item, Owner owner, Integer currentStock, Integer estimatedCapacity);

    /** Reuse the sale's immutable item identity for the same trade. */
    ChestShopShopRecord shopFromSale(
            Sign sign, ItemStack item, Owner owner, Integer stock, Integer capacity, ChestShopSaleRecord sale);

    /** Build a snapshot without loading its chunk (legacy registry import). */
    ChestShopShopRecord shop(
            org.bukkit.Location location,
            ItemStack item,
            Owner owner,
            BigDecimal buyPrice,
            BigDecimal sellPrice,
            int batch,
            Integer currentStock,
            Integer estimatedCapacity);

    /** Total item count across a stock array (nulls skipped). */
    int totalAmount(ItemStack[] stock);
}
