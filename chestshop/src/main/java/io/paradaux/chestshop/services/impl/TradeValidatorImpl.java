package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.CREATIVE_MODE_PROTECTION;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.INVALID_CLIENT_NAME;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.INVALID_SHOP;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_SPACE_IN_INVENTORY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_STOCK_IN_INVENTORY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NO_ECONOMY_ACCOUNT;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.SHOP_ACCOUNT_CLOSED;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.SHOP_DOES_NOT_BUY_THIS_ITEM;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.SHOP_DOES_NOT_HAVE_ENOUGH_MONEY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.SHOP_DOES_NOT_SELL_THIS_ITEM;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.TRADE_FAILED;
import static io.paradaux.chestshop.model.Transaction.TransactionType.BUY;
import static io.paradaux.chestshop.utils.PriceUtil.NO_PRICE;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Table;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.PartialFillCalculator;
import io.paradaux.chestshop.services.RestrictedSignService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.SignBreakService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.TradeValidator;
import io.paradaux.chestshop.services.WildcardItems;
import io.paradaux.chestshop.utils.BlockUtil;
import io.paradaux.chestshop.utils.MessageUtil;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.chestshop.utils.PriceUtil;
import io.paradaux.hibernia.framework.i18n.Message;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * Runs a shop interaction through the ordered pre-trade validation steps, mutating the
 * {@link PendingTransaction} (cancelling it, or adjusting its stock/price) as needed, then messages
 * the client (and, for full/out-of-stock, the owner) why a trade was cancelled. The steps run in the
 * exact order the former priority-ordered validators fired. Extracted from TransactionServiceImpl
 * (chestshop/structure/0001). Partial fills are resized by {@link PartialFillCalculator}.
 */
@Singleton
@lombok.extern.slf4j.Slf4j
public class TradeValidatorImpl implements TradeValidator {

    /** Cooldown table for owner out-of-stock / full-shop notifications: (owner, msgKey) → last-sent ms. */
    private final Table<UUID, String, Long> notificationCooldowns = HashBasedTable.create();

    // Cache the compiled valid-playername pattern, rebuilt only when the config string
    // changes, instead of recompiling the regex on every click (per-click hot path).
    private volatile String cachedPlayernameRegexp;
    private volatile Pattern cachedPlayernamePattern;

    private final EconomyService economy;
    private final AccountService accounts;
    private final SignBreakService signBreak;
    private final Message message;
    private final ItemService items;
    private final ChestShopConfiguration config;
    private final SignService signService;
    private final InventoryService inventoryService;
    private final AdminBypassService adminBypass;
    private final RestrictedSignService restrictedSign;
    private final PartialFillCalculator partialFill;
    private final ShopBlockService shopBlocks;

    /** Wall-clock source for the notification cooldown; injectable so tests drive it deterministically. */
    private final LongSupplier clock;

    @Inject
    TradeValidatorImpl(
            EconomyService economy,
            AccountService accounts,
            SignBreakService signBreak,
            Message message,
            ItemService items,
            ChestShopConfiguration config,
            SignService signService,
            InventoryService inventoryService,
            AdminBypassService adminBypass,
            RestrictedSignService restrictedSign,
            PartialFillCalculator partialFill,
            ShopBlockService shopBlocks) {
        this(
                economy,
                accounts,
                signBreak,
                message,
                items,
                config,
                signService,
                inventoryService,
                adminBypass,
                restrictedSign,
                partialFill,
                shopBlocks,
                System::currentTimeMillis);
    }

    /** Test seam: same as the injected constructor but with a supplied {@code clock}. */
    TradeValidatorImpl(
            EconomyService economy,
            AccountService accounts,
            SignBreakService signBreak,
            Message message,
            ItemService items,
            ChestShopConfiguration config,
            SignService signService,
            InventoryService inventoryService,
            AdminBypassService adminBypass,
            RestrictedSignService restrictedSign,
            PartialFillCalculator partialFill,
            ShopBlockService shopBlocks,
            LongSupplier clock) {
        this.economy = economy;
        this.accounts = accounts;
        this.signBreak = signBreak;
        this.message = message;
        this.items = items;
        this.config = config;
        this.signService = signService;
        this.inventoryService = inventoryService;
        this.adminBypass = adminBypass;
        this.restrictedSign = restrictedSign;
        this.partialFill = partialFill;
        this.shopBlocks = shopBlocks;
        this.clock = clock;
    }

    @Override
    public void validate(PendingTransaction ctx) {
        rejectUnusableOwnerAccount(ctx);
        rejectInvalidClientName(ctx);
        rejectCreativeMode(ctx);
        flagFreeShop(ctx);
        rejectMissingPrice(ctx);
        rejectInvalidShop(ctx);

        // External item normalization and trade gates run before stock/funds checks and settlement.
        io.paradaux.chestshop.integration.LegacyCompatibility.beforeTrade(ctx);

        if (config.isAllowPartialTransactions()) {
            partialFill.adjustBuy(ctx);
            partialFill.adjustSell(ctx);
        }

        // RestrictedSignService is a genuine cross-plugin sign access gate; its pre-trade check
        // is invoked here in the former @LOW slot.
        restrictedSign.onPreTransaction(ctx);

        if (!config.isAllowPartialTransactions() && !ctx.isCancelled()) {
            checkFundsAndStock(ctx);
        }
        checkPermissions(ctx);
        checkStockFits(ctx);

        reject(ctx);
    }

    /**
     * The checks that read the live world (the sign, the containers, the client's inventory and
     * permissions). Main thread only, and never messages: the caller reports through {@link #reject}.
     */
    @Override
    public void validateWorld(PendingTransaction ctx, boolean firstPass) {
        rejectInvalidClientName(ctx);
        rejectCreativeMode(ctx);
        flagFreeShop(ctx);
        rejectMissingPrice(ctx);
        rejectInvalidShop(ctx);
        if (!firstPass) {
            // Time has passed since the first pass: the shop must still be the one that was checked.
            rejectChangedShop(ctx);
        }

        // External item normalization and trade gates run once, before stock/space checks.
        if (firstPass) {
            io.paradaux.chestshop.integration.LegacyCompatibility.beforeTrade(ctx);
        }

        if (config.isAllowPartialTransactions()) {
            partialFill.adjustBuyWorld(ctx);
            partialFill.adjustSellWorld(ctx);
        }

        restrictedSign.onPreTransaction(ctx);

        if (!config.isAllowPartialTransactions() && !ctx.isCancelled()) {
            checkStock(ctx);
        }
        checkPermissions(ctx);
        checkStockFits(ctx);
    }

    /**
     * The checks that need the ledger (the owner's account, both sides' funds). They read no Bukkit
     * state, so they run off the main thread. A failure to reach the ledger rejects the trade
     * rather than guessing; the ledger itself enforces funds again when the money moves.
     */
    @Override
    public void validateEconomy(PendingTransaction ctx) {
        try {
            rejectUnusableOwnerAccount(ctx);
            if (config.isAllowPartialTransactions()) {
                partialFill.adjustBuyEconomy(ctx);
                partialFill.adjustSellEconomy(ctx);
            } else if (!ctx.isCancelled()) {
                checkFunds(ctx);
            }
        } catch (RuntimeException e) {
            log.warn("ChestShop could not check the economy for a trade", e);
            ctx.setCancelled(TRADE_FAILED);
        }
    }

    /** Message the client (and owner) why the trade was cancelled, then remove a flagged free shop. */
    @Override
    public void reject(PendingTransaction ctx) {
        sendErrorMessage(ctx);

        // Side effects run only after validation has fully concluded: a legacy free shop
        // flagged above is removed here, exactly once, so the validation steps themselves
        // stay pure outcome-setters.
        removeFlaggedFreeShop(ctx);
    }

    /** Drop a player's notification-cooldown rows (called from PlayerConnectListener on quit). */
    @Override
    public void clearNotificationCooldowns(UUID playerUuid) {
        if (config.getNotificationMessageCooldown() > 0) {
            notificationCooldowns.rowMap().remove(playerUuid);
        }
    }

    private Pattern playernamePattern() {
        String regexp = config.getValidPlayernameRegexp();
        if (!regexp.equals(cachedPlayernameRegexp)) {
            cachedPlayernamePattern = Pattern.compile(regexp);
            cachedPlayernameRegexp = regexp;
        }
        return cachedPlayernamePattern;
    }

    /**
     * A shop whose firm wallet was archived must not trade: the payment would land in an account the
     * firm can no longer use (PAR-584). A non-admin shop's owner must also exist in the ledger.
     * Both are ledger reads, so this is an economy check.
     */
    private void rejectUnusableOwnerAccount(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        UUID owner = ctx.getOwnerAccount().getUuid();
        if (economy.isClosedBusinessAccount(owner)) {
            ctx.setCancelled(SHOP_ACCOUNT_CLOSED);
            return;
        }
        if (!signService.isAdminShop(ctx.getSign()) && !economy.hasAccount(owner)) {
            ctx.setCancelled(NO_ECONOMY_ACCOUNT);
        }
    }

    /** Cancel if the shop's sign or container is no longer what the trade was priced against. */
    private void rejectChangedShop(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        Sign before = ctx.getSign();
        if (!(BlockUtil.getState(before.getBlock(), false) instanceof Sign live)) {
            ctx.setCancelled(INVALID_SHOP);
            return;
        }
        try {
            String[] original = before.getLines();
            String[] current = live.getLines();
            if (!SignService.getOwner(original).equals(SignService.getOwner(current))
                    || !SignService.getPrice(original).equals(SignService.getPrice(current))
                    || !SignService.getItem(original).equals(SignService.getItem(current))
                    || SignService.getQuantity(original) != SignService.getQuantity(current)) {
                ctx.setCancelled(INVALID_SHOP);
                return;
            }
        } catch (RuntimeException unreadable) {
            ctx.setCancelled(INVALID_SHOP);
            return;
        }
        if (ctx.getOwnerInventory() != null) {
            Container container = shopBlocks.liveContainer(live);
            if (container == null || !isSameInventory(container.getInventory(), ctx.getOwnerInventory())) {
                ctx.setCancelled(INVALID_SHOP);
            }
        }
    }

    /**
     * Whether two reads of a shop's inventory are the same container. A double chest is compared by
     * its halves: the server builds a new combined inventory on every read, and two are never equal.
     */
    private static boolean isSameInventory(Inventory now, Inventory before) {
        if (now instanceof DoubleChestInventory nowDouble && before instanceof DoubleChestInventory beforeDouble) {
            return nowDouble.getLeftSide().equals(beforeDouble.getLeftSide())
                    && nowDouble.getRightSide().equals(beforeDouble.getRightSide());
        }
        return now.equals(before);
    }

    /** Block trades by an admin-shop name or a client whose name fails the valid-name regex. */
    private void rejectInvalidClientName(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        String name = ctx.getClient().getName();
        if (signService.isAdminShop(name) || !playernamePattern().matcher(name).matches()) {
            ctx.setCancelled(INVALID_CLIENT_NAME);
        }
    }

    /** Optionally block creative-mode players from trading. */
    private void rejectCreativeMode(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        if (config.isIgnoreCreativeMode() && ctx.getClient().getGameMode() == GameMode.CREATIVE) {
            ctx.setCancelled(CREATIVE_MODE_PROTECTION);
        }
    }

    /**
     * Detect a free (price-0) shop that pre-dates the no-free-shops rule, unless
     * {@code ALLOW_FREE_SHOPS} permits them (PAR-88). Pure: it only cancels with
     * INVALID_SHOP (which sends the "invalid shop" message) and flags the shop for
     * removal — the actual de-registration + block break happens once, after validation,
     * in {@link #removeFlaggedFreeShop} (ADT-139).
     */
    private void flagFreeShop(PendingTransaction ctx) {
        if (config.isAllowFreeShops() || ctx.isCancelled()) {
            return;
        }
        Sign sign = ctx.getSign();
        if (sign == null) {
            return;
        }
        String price = SignService.getPrice(sign);
        if (!isFree(PriceUtil.getExactBuyPrice(price)) && !isFree(PriceUtil.getExactSellPrice(price))) {
            return;
        }
        ctx.setCancelled(INVALID_SHOP);
        ctx.setRejectedAsFreeShop(true);
    }

    /** Remove a free shop flagged by {@link #flagFreeShop}, after validation has concluded (ADT-139). */
    private void removeFlaggedFreeShop(PendingTransaction ctx) {
        if (!ctx.isRejectedAsFreeShop()) {
            return;
        }
        Sign sign = ctx.getSign();
        if (sign == null) {
            return;
        }
        signBreak.sendShopDestroyed(sign, ctx.getClient());
        sign.getBlock().breakNaturally();
    }

    private static boolean isFree(BigDecimal price) {
        return price.compareTo(PriceUtil.FREE) == 0;
    }

    /** Cancel if the shop has no price for the requested direction. */
    private void rejectMissingPrice(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        if (ctx.getExactPrice().compareTo(NO_PRICE) == 0) {
            ctx.setCancelled(
                    ctx.getTransactionType() == BUY ? SHOP_DOES_NOT_SELL_THIS_ITEM : SHOP_DOES_NOT_BUY_THIS_ITEM);
        }
    }

    /** Cancel if the trade has no stock, or a non-admin shop has no backing container. */
    private void rejectInvalidShop(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        if (isEmpty(ctx.getStock())) {
            ctx.setCancelled(INVALID_SHOP);
            return;
        }
        if (!signService.isAdminShop(ctx.getSign()) && ctx.getOwnerInventory() == null) {
            ctx.setCancelled(INVALID_SHOP);
        }
    }

    private static boolean isEmpty(ItemStack[] array) {
        for (ItemStack element : array) {
            if (element != null) {
                return false;
            }
        }
        return true;
    }

    /** Whole-amount funds + stock check (used when partial transactions are disabled). */
    private void checkFundsAndStock(PendingTransaction ctx) {
        checkFunds(ctx);
        if (!ctx.isCancelled()) {
            checkStock(ctx);
        }
    }

    /** Whole-amount funds check: the buyer on a BUY, the shop owner on a SELL. A ledger read. */
    private void checkFunds(PendingTransaction ctx) {
        if (ctx.getTransactionType() == BUY) {
            if (!economy.hasFunds(ctx.getClient().getUniqueId(), ctx.getExactPrice())) {
                ctx.setCancelled(CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY);
            }
        } else if (!economy.hasFunds(ctx.getOwnerAccount().getUuid(), ctx.getExactPrice())) {
            ctx.setCancelled(SHOP_DOES_NOT_HAVE_ENOUGH_MONEY);
        }
    }

    /** Whole-amount stock check: the shop's chest on a BUY, the seller's inventory on a SELL. */
    private void checkStock(PendingTransaction ctx) {
        if (ctx.getTransactionType() == BUY) {
            if (!ctx.isUnlimitedOwner() && !inventoryService.hasItems(ctx.getStock(), ctx.getOwnerInventory())) {
                ctx.setCancelled(NOT_ENOUGH_STOCK_IN_CHEST);
            }
        } else if (!inventoryService.hasItems(ctx.getStock(), ctx.getClientInventory())) {
            ctx.setCancelled(NOT_ENOUGH_STOCK_IN_INVENTORY);
        }
    }

    /** Per-item buy/sell permission check (supports per-material and #-prefixed nodes). */
    private void checkPermissions(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        Player client = ctx.getClient();
        boolean buy = ctx.getTransactionType() == BUY;

        String itemLine = SignService.getItem(ctx.getSign());
        if (itemLine.contains("#")
                && Permissions.hasPermissionSetFalse(
                        client, (buy ? Permissions.BUY_ID : Permissions.SELL_ID) + itemLine)) {
            ctx.setCancelled(CLIENT_DOES_NOT_HAVE_PERMISSION);
            return;
        }

        for (ItemStack stock : ctx.getStock()) {
            if (WildcardItems.isPattern(itemLine)) {
                String selectedCode = items.getName(stock);
                if (selectedCode != null
                        && Permissions.hasPermissionSetFalse(
                                client, (buy ? Permissions.BUY_ID : Permissions.SELL_ID) + selectedCode)) {
                    ctx.setCancelled(CLIENT_DOES_NOT_HAVE_PERMISSION);
                    return;
                }
            }
            String matID = stock.getType().toString().toLowerCase(Locale.ROOT);
            boolean hasPerm = buy
                    ? (adminBypass.has(client, Permissions.BUY)
                                    && !Permissions.hasPermissionSetFalse(client, Permissions.BUY_ID + matID))
                            || adminBypass.has(client, Permissions.BUY_ID + matID)
                    : (adminBypass.has(client, Permissions.SELL)
                                    && !Permissions.hasPermissionSetFalse(client, Permissions.SELL_ID + matID))
                            || adminBypass.has(client, Permissions.SELL_ID + matID);
            if (!hasPerm) {
                ctx.setCancelled(CLIENT_DOES_NOT_HAVE_PERMISSION);
                return;
            }
        }
    }

    /** Cancel if the receiving inventory (chest on SELL, client on BUY) can't hold the stock. */
    private void checkStockFits(PendingTransaction ctx) {
        if (ctx.isCancelled()) {
            return;
        }
        if (ctx.getTransactionType() == io.paradaux.chestshop.model.Transaction.TransactionType.SELL) {
            if (!ctx.isUnlimitedOwner() && !inventoryService.fits(ctx.getStock(), ctx.getOwnerInventory())) {
                ctx.setCancelled(NOT_ENOUGH_SPACE_IN_CHEST);
            }
        } else {
            if (!inventoryService.fits(ctx.getStock(), ctx.getClientInventory())) {
                ctx.setCancelled(NOT_ENOUGH_SPACE_IN_INVENTORY);
            }
        }
    }

    /** Tell the client (and, for full/out-of-stock, the owner) why a trade was cancelled. */
    private void sendErrorMessage(PendingTransaction ctx) {
        if (!ctx.isCancelled()) {
            return;
        }

        String messageKey = null;
        switch (ctx.getTransactionOutcome()) {
            case SHOP_DOES_NOT_BUY_THIS_ITEM -> messageKey = "chestshop.NO_SELLING_HERE";
            case SHOP_DOES_NOT_SELL_THIS_ITEM -> messageKey = "chestshop.NO_BUYING_HERE";
            case CLIENT_DOES_NOT_HAVE_PERMISSION -> messageKey = "chestshop.NO_PERMISSION";
            case CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY -> messageKey = "chestshop.NOT_ENOUGH_MONEY";
            case SHOP_DOES_NOT_HAVE_ENOUGH_MONEY -> messageKey = "chestshop.NOT_ENOUGH_MONEY_SHOP";
            case NOT_ENOUGH_SPACE_IN_CHEST -> {
                // SHOW_MESSAGE_FULL_SHOP gates the notice; /cstoggle may only hide it when CSTOGGLE_TOGGLES_FULL_SHOP
                // is on.
                if (config.isShowMessageFullShop()
                        && (!config.isCstoggleTogglesFullShop()
                                || !accounts.isIgnoring(ctx.getOwnerAccount().getUuid()))) {
                    sendShopLocationMessage(ctx, "chestshop.NOT_ENOUGH_SPACE_IN_YOUR_SHOP", "seller");
                }
                messageKey = "chestshop.NOT_ENOUGH_SPACE_IN_CHEST";
            }
            case NOT_ENOUGH_SPACE_IN_INVENTORY -> messageKey = "chestshop.NOT_ENOUGH_SPACE_IN_INVENTORY";
            case NOT_ENOUGH_STOCK_IN_INVENTORY -> messageKey = "chestshop.NOT_ENOUGH_ITEMS_TO_SELL";
            case NOT_ENOUGH_STOCK_IN_CHEST -> {
                // SHOW_MESSAGE_OUT_OF_STOCK gates the notice; /cstoggle may only hide it when
                // CSTOGGLE_TOGGLES_OUT_OF_STOCK is on.
                if (config.isShowMessageOutOfStock()
                        && (!config.isCstoggleTogglesOutOfStock()
                                || !accounts.isIgnoring(ctx.getOwnerAccount().getUuid()))) {
                    sendShopLocationMessage(ctx, "chestshop.NOT_ENOUGH_STOCK_IN_YOUR_SHOP", "buyer");
                }
                messageKey = "chestshop.NOT_ENOUGH_STOCK";
            }
            case SHOP_ACCOUNT_CLOSED -> messageKey = "chestshop.SHOP_ACCOUNT_CLOSED";
            case NO_ECONOMY_ACCOUNT -> messageKey = "chestshop.NO_ECONOMY_ACCOUNT";
            case TRADE_FAILED -> messageKey = "chestshop.TRADE_FAILED";
            case CLIENT_DEPOSIT_FAILED -> messageKey = "chestshop.CLIENT_DEPOSIT_FAILED";
            case SHOP_DEPOSIT_FAILED -> {
                sendMessageToOwner(ctx.getOwnerAccount(), "chestshop.SHOP_DEPOSIT_FAILED_OWNER", new String[0]);
                messageKey = "chestshop.SHOP_DEPOSIT_FAILED";
            }
            case SHOP_IS_RESTRICTED -> messageKey = "chestshop.ACCESS_DENIED";
            case INVALID_SHOP -> messageKey = "chestshop.INVALID_SHOP_DETECTED";
            case INVALID_CLIENT_NAME -> messageKey = "chestshop.INVALID_CLIENT_NAME";
            case CREATIVE_MODE_PROTECTION -> messageKey = "chestshop.TRADE_DENIED_CREATIVE_MODE";
            default -> {}
        }

        if (messageKey != null) {
            message.send(ctx.getClient(), messageKey);
        }
    }

    private void sendShopLocationMessage(PendingTransaction ctx, String key, String actorPlaceholder) {
        Location loc = ctx.getSign().getLocation();
        sendMessageToOwner(
                ctx.getOwnerAccount(),
                key,
                new String[] {
                    "price",
                    economy.format(ctx.getExactPrice()),
                    actorPlaceholder,
                    ctx.getClient().getName(),
                    "world",
                    io.paradaux.chestshop.utils.LocationUtil.worldName(loc), // ADT-140: world may be unloaded
                    "x",
                    String.valueOf(loc.getBlockX()),
                    "y",
                    String.valueOf(loc.getBlockY()),
                    "z",
                    String.valueOf(loc.getBlockZ())
                },
                ctx.getStock());
    }

    private void sendMessageToOwner(Account ownerAccount, String key, String[] replacements, ItemStack... stock) {
        Player player = Bukkit.getPlayer(ownerAccount.getUuid());
        if (player == null) {
            return; // owner isn't on this server — nothing to notify
        }

        if (config.getNotificationMessageCooldown() > 0) {
            String cacheKey = key + "|" + String.join(",", replacements) + "|" + items.getItemList(stock);
            Long last = notificationCooldowns.get(ownerAccount.getUuid(), cacheKey);
            long now = clock.getAsLong();
            if (last != null && last + config.getNotificationMessageCooldown() * 1000L > now) {
                return;
            }
            notificationCooldowns.put(ownerAccount.getUuid(), cacheKey, now);
        }

        String itemList = items.getItemList(stock);
        player.sendMessage(message.component(
                key, MessageUtil.values(true, ImmutableMap.of("material", itemList, "item", itemList), replacements)));
    }
}
