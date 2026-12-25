package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.CreatedShop;
import io.paradaux.chestshop.model.DestroyedShop;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.InventorySnapshot;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopStockPublisher;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.WildcardItems;
import io.paradaux.chestshop.utils.PriceUtil;
import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Keeps the market sales tracker + live shop registry in sync with ChestShop activity, extracted
 * from {@code MarketListener} (chestshop/structure/0002). The Bukkit {@code onInventoryClose}
 * handler stays in the listener and delegates to {@link #onInventoryClose}; the other three hooks
 * are invoked directly by {@code TransactionService}/{@code ShopService}. All are fully guarded —
 * analytics must never disrupt a trade.
 *
 * <p>Sign item lines are resolved through {@link ItemService#parse} (custom item → alias →
 * vanilla), never the vanilla-only item-code decoder, so Nexo-id and alias shops are registered
 * like any other. The shop's floating preview follows the registry from here too.
 */
@Singleton
@Slf4j
public class MarketSyncServiceImpl implements MarketSyncService {

    private final JavaPlugin plugin;
    private final MarketService marketService;
    private final ItemService items;
    private final SignService signService;
    private final ShopBlockService shopBlockService;
    private final AccountService accounts;
    private final PreviewService previews;
    private final ShopStockPublisher stockPublisher;

    @Inject
    public MarketSyncServiceImpl(
            JavaPlugin plugin,
            MarketService marketService,
            ItemService items,
            SignService signService,
            ShopBlockService shopBlockService,
            AccountService accounts,
            PreviewService previews,
            ShopStockPublisher stockPublisher) {
        this.plugin = plugin;
        this.marketService = marketService;
        this.items = items;
        this.signService = signService;
        this.shopBlockService = shopBlockService;
        this.accounts = accounts;
        this.previews = previews;
        this.stockPublisher = stockPublisher;
    }

    // Invoked directly by TransactionService#process (was a @MONITOR Transaction listener).
    @Override
    public void onTransaction(Transaction event) {
        if (!marketService.enabled()) return;
        try {
            ItemStack[] stock = event.getStock();
            if (stock == null || stock.length == 0 || stock[0] == null) return;
            ItemStack item = stock[0];
            int quantity = marketService.totalAmount(stock);
            Sign sign = event.getSign();
            boolean admin = signService.isAdminShop(sign);
            UUID ownerUuid =
                    event.getOwnerAccount() != null ? event.getOwnerAccount().getUuid() : null;
            MarketService.Owner owner = marketService.ownerFromUuid(ownerUuid, admin);
            String direction = event.getTransactionType() == Transaction.TransactionType.BUY ? "BUY" : "SELL";
            Integer shopStock = admin ? null : marketService.stockOf(item, event.getOwnerInventory());
            Integer capacity = admin ? null : marketService.capacityOf(item, event.getOwnerInventory());

            MarketApi market = marketService.market();
            market.recordSale(marketService.sale(
                    sign,
                    item,
                    quantity,
                    event.getClient().getUniqueId(),
                    owner,
                    event.getExactPrice(),
                    event.getSalesTax(),
                    direction,
                    shopStock,
                    event.getSettlementTxnId()));
            if (!hideWildcard(sign, SignService.getItem(sign))) {
                market.upsertShop(marketService.shop(sign, item, owner, shopStock, capacity));
                stockPublisher.recorded(sign.getLocation(), shopStock, capacity);
            }
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
            // analytics only
        }
    }

    @Override
    public MarketService.Owner resolveOwner(PendingTransaction trade) {
        if (!marketService.enabled()) return null;
        try {
            UUID ownerUuid =
                    trade.getOwnerAccount() != null ? trade.getOwnerAccount().getUuid() : null;
            return marketService.ownerFromUuid(ownerUuid, signService.isAdminShop(trade.getSign()));
        } catch (Throwable t) {
            log.debug("market analytics owner lookup failed (non-fatal)", t);
            return null;
        }
    }

    @Override
    public SaleCapture captureSale(Transaction event, MarketService.Owner owner) {
        if (owner == null || !marketService.enabled()) return null;
        try {
            ItemStack[] stock = event.getStock();
            if (stock == null || stock.length == 0 || stock[0] == null) return null;
            ItemStack item = stock[0];
            int quantity = marketService.totalAmount(stock);
            Sign sign = event.getSign();
            boolean admin = signService.isAdminShop(sign);
            String direction = event.getTransactionType() == Transaction.TransactionType.BUY ? "BUY" : "SELL";
            Integer shopStock = admin ? null : marketService.stockOf(item, event.getOwnerInventory());
            Integer capacity = admin ? null : marketService.capacityOf(item, event.getOwnerInventory());
            if ("SELL".equals(direction)) {
                // The goods of a sale to the shop are held by the trade until the money settles, so
                // the container does not show them yet. The rows describe the shop after the trade.
                shopStock = shopStock == null ? null : shopStock + quantity;
                capacity = capacity == null ? null : Math.max(0, capacity - quantity);
            }
            // Tax and txn id are not known until the money settles; recordSale fills them in.
            ChestShopSaleRecord sale = marketService.sale(
                    sign,
                    item,
                    quantity,
                    event.getClient().getUniqueId(),
                    owner,
                    event.getExactPrice(),
                    java.math.BigDecimal.ZERO,
                    direction,
                    shopStock,
                    null);
            boolean hidden = WildcardItems.isPattern(SignService.getItem(sign));
            ChestShopShopRecord shop =
                    hidden ? null : marketService.shopFromSale(sign, item, owner, shopStock, capacity, sale);
            return new SaleCapture(sale, shop, sign.getLocation(), shopStock, capacity, hidden);
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
            return null;
        }
    }

    @Override
    public void recordSale(SaleCapture capture, Transaction event) {
        if (capture == null) return;
        try {
            ChestShopSaleRecord s = capture.sale();
            marketService
                    .market()
                    .recordSale(new ChestShopSaleRecord(
                            event.getSettlementTxnId(),
                            s.direction(),
                            s.customerUuid(),
                            s.shopAccountId(),
                            s.shopAccountType(),
                            s.shopFirmId(),
                            s.shopOwnerUuid(),
                            s.adminShop(),
                            s.material(),
                            s.itemKey(),
                            s.itemName(),
                            s.itemCustom(),
                            s.itemData(),
                            s.quantity(),
                            s.unitPrice(),
                            s.totalPrice(),
                            event.getSalesTax(),
                            s.world(),
                            s.signX(),
                            s.signY(),
                            s.signZ(),
                            s.shopStock()));
        } catch (Throwable t) {
            var sale = capture.sale();
            log.warn(
                    "Sale record failed (non-fatal): txnId={} world={} sign={},{},{}",
                    event.getSettlementTxnId(),
                    sale.world(),
                    sale.signX(),
                    sale.signY(),
                    sale.signZ(),
                    t);
        }
    }

    @Override
    public void publishShop(SaleCapture capture) {
        if (capture == null) return;
        try {
            if (capture.hiddenWildcard()) {
                hideWildcardAt(capture.sign());
                return;
            }
            marketService.market().upsertShop(capture.shop());
            stockPublisher.recorded(capture.sign(), capture.stock(), capture.capacity());
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
        }
    }

    // Invoked directly by ShopService#onCreated (was a @MONITOR CreatedShop listener).
    @Override
    public void onShopCreated(CreatedShop event) {
        if (!marketService.enabled()) return;
        try {
            Sign sign = event.getSign();
            String[] lines = event.getSignLines();
            String itemCode = lines[SignService.ITEM_LINE];
            if (hideWildcard(sign, itemCode)) return;
            boolean admin = signService.isAdminShop(lines);
            UUID ownerUuid =
                    event.getOwnerAccount() != null ? event.getOwnerAccount().getUuid() : null;
            Inventory container = (!admin && event.getContainer() != null)
                    ? event.getContainer().getInventory()
                    : null;
            var _ = register(new ShopSnapshot(
                    sign.getLocation(),
                    itemCode,
                    lines.clone(),
                    ownerUuid,
                    false,
                    admin,
                    admin ? null : InventorySnapshot.of(container)));
            Location l = sign.getLocation();
            previews.refresh(worldName(l), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
        }
    }

    // Invoked directly by ShopService#onDestroyed (was a @MONITOR DestroyedShop listener).
    @Override
    public void onSupportLost(Location location, String[] lines, Runnable logRemoval) {
        // Only text and coordinates leave this thread. Keep logging independent of the SQL outcome.
        java.util.function.BooleanSupplier validate = () -> {
            if (!signService.isValid(lines)) return false;
            try {
                logRemoval.run();
            } catch (RuntimeException failure) {
                log.warn("Failed to enqueue a shop removal log", failure);
            }
            return true;
        };
        if (!marketService.enabled()) {
            io.paradaux.chestshop.ChestShop.runInAsyncThread(() -> {
                if (signService.isValid(lines)) logRemoval.run();
            });
            return;
        }
        String world = worldName(location);
        int x = location.getBlockX(), y = location.getBlockY(), z = location.getBlockZ();
        previews.destroy(world, x, y, z);
        stockPublisher.forget(location);
        var api = marketService.market();
        if (api instanceof io.paradaux.chestshop.services.OrderedMarketWriter writer) {
            writer.deactivateIf(world, x, y, z, validate);
        } else if (validate.getAsBoolean()) {
            api.deactivateShop(world, x, y, z);
        }
    }

    @Override
    public void onShopDestroyed(DestroyedShop event) {
        if (!marketService.enabled()) return;
        try {
            Location l = event.getSign().getLocation();
            previews.destroy(worldName(l), l.getBlockX(), l.getBlockY(), l.getBlockZ());
            marketService.market().deactivateShop(worldName(l), l.getBlockX(), l.getBlockY(), l.getBlockZ());
            stockPublisher.forget(l);
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
        }
    }

    @Override
    public void onInventoryClose(InventoryHolder holder, Inventory inv) {
        if (!marketService.enabled()) return;
        try {
            if (holder == null) return;
            syncClosedInventory(shopBlockService.findConnectedShopSigns(holder), inv);
        } catch (Throwable t) {
            log.debug("market close lookup failed", t);
        }
    }

    @Override
    public void syncClosedInventory(List<Sign> signs, Inventory inv) {
        if (!marketService.enabled()) return;
        try {
            if (signs.isEmpty()) return;
            for (Sign sign : signs) {
                String[] lines = sign.getLines();
                if (signService.isAdminShop(lines)) continue;
                // The preview reload waits for the queued registration before it reads the row.
                var _ = registerShop(sign, lines, false, inv);
                Location l = sign.getLocation();
                previews.refresh(worldName(l), l.getBlockX(), l.getBlockY(), l.getBlockZ());
            }
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
        }
    }

    @Override
    public CompletableFuture<Boolean> registerShop(Sign sign) {
        return registerShop(sign, null);
    }

    @Override
    public CompletableFuture<Boolean> registerShop(Sign sign, String[] capturedLines) {
        if (!marketService.enabled()) return CompletableFuture.completedFuture(false);
        try {
            String[] lines = capturedLines != null ? capturedLines : sign.getLines();
            boolean admin = signService.isAdminShop(lines);
            Container container = admin ? null : shopBlockService.liveContainer(sign);
            return registerShop(sign, lines, admin, container == null ? null : container.getInventory());
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
            return CompletableFuture.completedFuture(false);
        }
    }

    private CompletableFuture<Boolean> registerShop(Sign sign, String[] lines, boolean admin, Inventory inventory) {
        String itemCode = SignService.getItem(lines);
        if (hideWildcard(sign, itemCode)) return CompletableFuture.completedFuture(false);
        return register(new ShopSnapshot(
                sign.getLocation(),
                itemCode,
                lines.clone(),
                null,
                true,
                admin,
                admin ? null : InventorySnapshot.of(inventory)));
    }

    /** Created shops supply an account (possibly absent). Scanned shops need name resolution. */
    private record ShopSnapshot(
            Location location,
            String itemCode,
            String[] lines,
            UUID ownerUuid,
            boolean resolveOwnerName,
            boolean admin,
            InventorySnapshot inventory) {}

    /**
     * Queue the row build on the registry writer (PAR-586): parsing a stored item code, resolving
     * the owner account and firm, and encoding the item identity all read the database, so none of
     * it may run on the server thread. Must be called on the main thread.
     */
    private CompletableFuture<Boolean> register(ShopSnapshot snapshot) {
        // This snapshot is newer than any queued hopper observation for the shop, and the row it
        // writes carries its own stock; drop the queued one and let the next change publish again.
        stockPublisher.forget(snapshot.location());
        return marketService.upsertResolved(() -> resolve(snapshot));
    }

    /** Runs on the registry writer; {@code null} if the item or owner cannot be resolved. */
    private ChestShopShopRecord resolve(ShopSnapshot s) {
        ItemStack item = items.parse(s.itemCode());
        if (item == null) return null;
        MarketService.Owner owner;
        if (s.admin()) {
            owner = marketService.ownerFromUuid(null, true);
        } else {
            UUID ownerUuid = s.ownerUuid();
            if (s.resolveOwnerName()) {
                // A sign-derived snapshot: the owner is a name to resolve. (A creation event instead
                // carries the account it already resolved, which may legitimately be absent.)
                Account account = accounts.resolveAccount(SignService.getOwner(s.lines()));
                if (account == null) return null; // owner not resolvable: skip rather than write a half row
                ownerUuid = account.getUuid();
                if (ownerUuid == null) return null;
            }
            owner = marketService.ownerFromUuid(ownerUuid, false);
        }
        Integer stock = s.inventory() != null ? marketService.stockIn(item, s.inventory()) : null;
        Integer capacity = s.inventory() != null ? marketService.capacityIn(item, s.inventory()) : null;
        Integer quantity = quantityOrNull(s.lines());
        String price = SignService.getPrice(s.lines());
        return marketService.shop(
                s.location(),
                item,
                owner,
                PriceUtil.getExactBuyPrice(price),
                PriceUtil.getExactSellPrice(price),
                quantity != null ? quantity : Math.max(1, item.getAmount()),
                stock,
                capacity);
    }

    private static Integer quantityOrNull(String[] lines) {
        try {
            return SignService.getQuantity(lines);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void onBlockReplaced(String world, int x, int y, int z) {
        if (!marketService.enabled()) return;
        try {
            World loaded = plugin.getServer().getWorld(world);
            if (loaded == null || !loaded.isChunkLoaded(x >> 4, z >> 4)) return;
            if (loaded.getBlockAt(x, y, z).getState(false) instanceof Sign sign) {
                String[] lines = sign.getLines();
                if (signService.isValid(lines)) {
                    var _ = registerShop(sign, lines);
                    previews.refresh(world, x, y, z);
                    return;
                }
            }
            previews.destroy(world, x, y, z);
            marketService.market().deactivateShop(world, x, y, z);
            stockPublisher.forget(world, x, y, z);
        } catch (Throwable t) {
            log.debug("market analytics hook failed (non-fatal)", t);
        }
    }

    private boolean hideWildcard(Sign sign, String itemCode) {
        if (!WildcardItems.isPattern(itemCode)) return false;
        hideWildcardAt(sign.getLocation());
        return true;
    }

    private void hideWildcardAt(Location l) {
        previews.destroy(worldName(l), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        marketService.market().deactivateShop(worldName(l), l.getBlockX(), l.getBlockY(), l.getBlockZ());
        stockPublisher.forget(l);
    }

    private static String worldName(Location l) {
        return l.getWorld() != null ? l.getWorld().getName() : null;
    }
}
