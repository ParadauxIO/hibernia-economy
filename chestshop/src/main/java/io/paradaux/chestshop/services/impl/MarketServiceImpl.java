package io.paradaux.chestshop.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.api.BusinessApi;
import io.paradaux.chestshop.services.BusinessAccountService;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.InventorySnapshot;
import io.paradaux.chestshop.services.ItemCodeService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.OrderedMarketWriter;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.utils.MaterialUtil;
import io.paradaux.chestshop.utils.PriceUtil;
import io.paradaux.chestshop.utils.SignText;
import io.paradaux.treasury.api.MarketApi;
import io.paradaux.treasury.api.ShopQueryApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.api.market.ChestShopSaleRecord;
import io.paradaux.treasury.api.market.ChestShopShopRecord;
import io.paradaux.treasury.model.economy.Account;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Sign;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * Holds the Treasury market APIs (resolved at enable) and builds the MarketApi DTOs from ChestShop
 * data. Merged the former static {@code MarketHook} (API holder) + {@code MarketRecords} (DTO
 * builder) into one service (PAR-316). Custom-item identity routes through {@link ItemService} so
 * a Nexo/custom item resolves to its real code, falling back to vanilla when unclaimed.
 */
@Singleton
@Slf4j
public class MarketServiceImpl implements MarketService {

    /** Mirrors ChestShop's synthetic-UUID scheme for business accounts: UUID(MSB, accountId). */
    static final long BUSINESS_UUID_MSB = 0xC5B0000000000000L;

    private final ItemService items;
    private final ItemCodeService itemCodes;
    private final InventoryService inventoryService;
    private final BusinessAccountService businessAccounts;

    private volatile MarketApi market;
    private volatile ShopQueryApi shopQuery;
    private volatile TreasuryApi treasury;
    private volatile BusinessApi business;

    @Inject
    public MarketServiceImpl(
            ItemService items,
            ItemCodeService itemCodes,
            InventoryService inventoryService,
            BusinessAccountService businessAccounts) {
        this.items = items;
        this.itemCodes = itemCodes;
        this.inventoryService = inventoryService;
        this.businessAccounts = businessAccounts;
    }

    @Override
    public void init() {
        MarketApi api = load(MarketApi.class);
        market = api == null ? null : new OrderedMarketWriter(api);
        shopQuery = load(ShopQueryApi.class);
        treasury = load(TreasuryApi.class);
        // Business is a soft dependency: its API classes only exist when the plugin is installed,
        // so the class literal must not be touched otherwise (NoClassDefFoundError at enable).
        business = businessInstalled() ? load(BusinessApi.class) : null;
        log.info("ChestShop market tracker {}", enabled() ? "enabled" : "disabled (Treasury MarketApi not available)");
        log.info(
                "ChestShop /find search {}",
                searchEnabled() ? "enabled" : "disabled (Treasury ShopQueryApi not available)");
    }

    private static boolean businessInstalled() {
        try {
            return Bukkit.getPluginManager().getPlugin("Business") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static <T> T load(Class<T> type) {
        try {
            RegisteredServiceProvider<T> rsp = Bukkit.getServicesManager().getRegistration(type);
            return rsp != null ? rsp.getProvider() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public boolean enabled() {
        return market != null && treasury != null;
    }

    @Override
    public boolean searchEnabled() {
        return shopQuery != null;
    }

    @Override
    public MarketApi market() {
        return market;
    }

    private volatile boolean writesHeld;

    @Override
    public void holdShopWrites(boolean hold) {
        writesHeld = hold;
    }

    @Override
    public boolean shopWritesHeld() {
        return writesHeld;
    }

    @Override
    public CompletableFuture<Boolean> upsertResolved(Supplier<ChestShopShopRecord> resolve) {
        // init() only ever installs the ordered writer; without a MarketApi nothing is written.
        return !writesHeld && market instanceof OrderedMarketWriter writer
                ? writer.upsertResolved(resolve)
                : CompletableFuture.completedFuture(false);
    }

    @Override
    public void awaitWrites() {
        if (market instanceof OrderedMarketWriter writer) writer.awaitWrites();
    }

    @Override
    public boolean awaitWrites(long timeoutMillis) {
        return !(market instanceof OrderedMarketWriter writer) || writer.awaitWrites(timeoutMillis);
    }

    @Override
    public void close() {
        if (market instanceof OrderedMarketWriter writer) writer.close();
    }

    @Override
    public ShopQueryApi shopQuery() {
        return shopQuery;
    }

    @Override
    public TreasuryApi treasury() {
        return treasury;
    }

    @Override
    public BusinessApi business() {
        return business;
    }

    // ── owner classification ───────────────────────────────────────────────

    @Override
    public Owner ownerFromUuid(UUID ownerUuid, boolean adminShop) {
        if (adminShop || ownerUuid == null) {
            return new Owner(null, null, null, null, true);
        }
        int accountId;
        if (ownerUuid.getMostSignificantBits() == BUSINESS_UUID_MSB) {
            accountId = (int) ownerUuid.getLeastSignificantBits();
        } else {
            Account personal = treasury.getAccountByUUID(ownerUuid);
            if (personal == null) {
                return new Owner(null, null, null, null, false);
            }
            accountId = personal.getAccountId();
        }
        return classify(accountId);
    }

    private Owner classify(int accountId) {
        Account acc = treasury.getAccountById(accountId);
        if (acc == null) {
            return new Owner(accountId, null, null, null, false);
        }
        String type = acc.getAccountType() != null ? acc.getAccountType().name() : null;
        UUID ownerUuid = "PERSONAL".equals(type) ? acc.getOwnerUuid() : null;
        Integer firmId = null;
        if ("BUSINESS".equals(type) && business != null) {
            // The firm link never changes, so this is served from memory after the first lookup
            // instead of reading Business on whichever thread classifies the owner.
            firmId = businessAccounts.firmIdOfAccount(accountId);
        }
        return new Owner(accountId, type, firmId, ownerUuid, false);
    }

    // ── item identity (custom-aware, via ItemService) ──────────────────────

    private String canonicalCode(ItemStack item) {
        try {
            return items.getName(item, 0);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public String itemKeyOf(ItemStack item) {
        return identity(item).key();
    }

    private record ItemIdentity(String key, String name, boolean custom, String data) {}

    /** Resolve plugin item identity once per observation, not once per DTO field. */
    private ItemIdentity identity(ItemStack item) {
        String canonical = canonicalCode(item);
        String vanilla = itemCodes.encode(item, 0);
        boolean custom = (canonical != null && vanilla != null && !canonical.equalsIgnoreCase(vanilla))
                || (vanilla != null && vanilla.contains("#"))
                || item.hasItemMeta();
        String key = canonical != null ? canonical : itemCodes.encode(item, MaterialUtil.MAXIMUM_SIGN_WIDTH);
        if (key != null && items.hasFallbackName(item)) {
            // No stored code, so the name is only the material (or custom id) that other items share.
            // Reading never creates a code; the trailing marker keeps this key from being mistaken
            // for theirs. Items on a shop sign always have their code already, and a sale stores
            // one first (soldIdentity), so this is the key only when that could not be done.
            key = key + ItemService.UNREGISTERED_KEY_MARKER;
        }
        return new ItemIdentity(key, itemName(item, custom, canonical), custom, itemData(item, custom));
    }

    /**
     * The identity of an item that is being sold. Each item is recorded under its own key, so one
     * that reaches a sale without a stored code (through a wildcard shop) is given its code here.
     */
    private ItemIdentity soldIdentity(ItemStack item) {
        if (items.hasFallbackName(item)) {
            try {
                items.registerName(item, 0);
            } catch (RuntimeException e) {
                log.debug("no code could be stored for a sold item; its sale keeps the shared key", e);
            }
        }
        return identity(item);
    }

    private String itemName(ItemStack item, boolean custom, String canonical) {
        if (item.hasItemMeta()) {
            ItemMeta meta = item.getItemMeta();
            net.kyori.adventure.text.Component displayName = meta != null ? meta.displayName() : null;
            if (displayName != null) {
                String name = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                        .serialize(displayName)
                        .trim();
                if (!name.isEmpty()) {
                    return name;
                }
            }
        }
        String readable = readableName(item);
        if (readable != null && !readable.equals(canonical)) {
            return readable; // potion/enchanted-book shorthand, as on the sign (PAR-569)
        }
        if (custom) {
            String code = canonical;
            if (code != null && !code.isBlank()) {
                return pretty(code);
            }
        }
        return pretty(item.getType().name());
    }

    private String readableName(ItemStack item) {
        try {
            return items.getDisplayName(item);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** "DIAMOND_SWORD" / "nexo:ruby_sword#02" -> "Diamond Sword" / "Ruby Sword". */
    private static String pretty(String raw) {
        if (raw == null) {
            return null;
        }
        String base = raw;
        int hash = base.indexOf('#');
        if (hash >= 0) {
            base = base.substring(0, hash);
        }
        int colon = base.lastIndexOf(':');
        if (colon >= 0) {
            base = base.substring(colon + 1);
        }
        StringBuilder sb = new StringBuilder();
        for (String word : base.toLowerCase(Locale.ROOT).split("[_\\s]+")) {
            if (word.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return sb.length() > 0 ? sb.toString() : raw;
    }

    private String itemData(ItemStack item, boolean custom) {
        if (!custom) {
            return null;
        }
        try {
            YamlConfiguration yc = new YamlConfiguration();
            yc.set("item", item);
            return yc.saveToString();
        } catch (Throwable t) {
            return null;
        }
    }

    // ── stock + DTO builders ───────────────────────────────────────────────

    @Override
    public InventoryService.Stock measure(ItemStack item, Inventory inventory) {
        return inventoryService.measure(item, inventory);
    }

    @Override
    public int stockOf(ItemStack item, Inventory inventory) {
        return inventory == null ? 0 : inventoryService.getAmount(item, inventory);
    }

    @Override
    public Integer capacityOf(ItemStack item, Inventory inventory) {
        return inventory == null ? null : inventoryService.getRemainingCapacity(item, inventory);
    }

    @Override
    public int stockIn(ItemStack item, InventorySnapshot inventory) {
        return inventory == null ? 0 : inventoryService.getAmountIn(item, inventory);
    }

    @Override
    public Integer capacityIn(ItemStack item, InventorySnapshot inventory) {
        return inventory == null ? null : inventoryService.getRemainingCapacityIn(item, inventory);
    }

    private static BigDecimal nonNegativeOrNull(BigDecimal v) {
        return (v == null || v.signum() < 0) ? null : v;
    }

    @Override
    public ChestShopSaleRecord sale(
            Sign sign,
            ItemStack item,
            int quantity,
            UUID customer,
            Owner owner,
            BigDecimal total,
            BigDecimal tax,
            String direction,
            Integer shopStock,
            Long txnId) {
        Location l = sign.getLocation();
        BigDecimal unit = quantity > 0 ? total.divide(BigDecimal.valueOf(quantity), 4, RoundingMode.HALF_UP) : total;
        ItemIdentity identity = soldIdentity(item);
        return new ChestShopSaleRecord(
                txnId,
                direction,
                customer,
                owner.accountId(),
                owner.type(),
                owner.firmId(),
                owner.ownerUuid(),
                owner.admin(),
                item.getType().name(),
                identity.key(),
                identity.name(),
                identity.custom(),
                identity.data(),
                quantity,
                unit,
                total,
                tax != null ? tax : BigDecimal.ZERO,
                worldName(l),
                l.getBlockX(),
                l.getBlockY(),
                l.getBlockZ(),
                owner.admin() ? null : shopStock);
    }

    @Override
    public ChestShopShopRecord shop(
            Sign sign, ItemStack item, Owner owner, Integer currentStock, Integer estimatedCapacity) {
        return shopFromSale(sign, item, owner, currentStock, estimatedCapacity, null);
    }

    @Override
    public ChestShopShopRecord shopFromSale(
            Sign sign,
            ItemStack item,
            Owner owner,
            Integer currentStock,
            Integer estimatedCapacity,
            ChestShopSaleRecord sale) {
        Location l = sign.getLocation();
        String priceLine = SignText.getLine(sign, SignService.PRICE_LINE);
        int batch;
        try {
            batch = SignService.getQuantity(sign);
        } catch (RuntimeException e) {
            batch = Math.max(1, item.getAmount());
        }
        return shop(
                l,
                item,
                owner,
                PriceUtil.getExactBuyPrice(priceLine),
                PriceUtil.getExactSellPrice(priceLine),
                batch,
                currentStock,
                estimatedCapacity,
                sale == null
                        ? identity(item)
                        : new ItemIdentity(sale.itemKey(), sale.itemName(), sale.itemCustom(), sale.itemData()));
    }

    @Override
    public ChestShopShopRecord shop(
            Location l,
            ItemStack item,
            Owner owner,
            BigDecimal buyPrice,
            BigDecimal sellPrice,
            int batch,
            Integer currentStock,
            Integer estimatedCapacity) {
        return shop(l, item, owner, buyPrice, sellPrice, batch, currentStock, estimatedCapacity, identity(item));
    }

    private ChestShopShopRecord shop(
            Location l,
            ItemStack item,
            Owner owner,
            BigDecimal buyPrice,
            BigDecimal sellPrice,
            int batch,
            Integer currentStock,
            Integer estimatedCapacity,
            ItemIdentity identity) {
        return new ChestShopShopRecord(
                worldName(l),
                l.getBlockX(),
                l.getBlockY(),
                l.getBlockZ(),
                owner.admin(),
                owner.accountId(),
                owner.type(),
                owner.firmId(),
                owner.ownerUuid(),
                item.getType().name(),
                identity.key(),
                identity.name(),
                identity.custom(),
                identity.data(),
                nonNegativeOrNull(buyPrice),
                nonNegativeOrNull(sellPrice),
                batch,
                owner.admin() ? null : currentStock,
                owner.admin() ? null : estimatedCapacity,
                worldUuid(l));
    }

    @Override
    public int totalAmount(ItemStack[] stock) {
        return Arrays.stream(stock)
                .filter(Objects::nonNull)
                .mapToInt(ItemStack::getAmount)
                .sum();
    }

    private static String worldName(Location l) {
        return l.getWorld() != null ? l.getWorld().getName() : null;
    }

    private static UUID worldUuid(Location l) {
        return l.getWorld() != null ? l.getWorld().getUID() : null;
    }
}
