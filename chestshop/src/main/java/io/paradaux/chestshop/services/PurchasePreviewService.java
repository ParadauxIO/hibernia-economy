package io.paradaux.chestshop.services;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.ItemStack;

/** A single-use offer. Confirmation rebuilds the trade against live stock, permissions and prices. */
@Singleton
public final class PurchasePreviewService {
    private final TransactionService transactions;
    private final AccountService accounts;
    private final ProtectionService protection;
    private final SignService signs;
    private final ChestShopConfiguration config;
    private final Message message;
    private final MaterialService materials;

    @Inject
    public PurchasePreviewService(
            TransactionService transactions,
            AccountService accounts,
            ProtectionService protection,
            SignService signs,
            ChestShopConfiguration config,
            Message message,
            MaterialService materials) {
        this.materials = materials;
        this.transactions = transactions;
        this.accounts = accounts;
        this.protection = protection;
        this.signs = signs;
        this.config = config;
        this.message = message;
    }

    public static final class Offer {
        private final UUID player;
        private final Block block;
        private final String owner;
        private final String item;
        private final String priceLine;
        private final int quantity;
        private final Action action;
        private final ItemStack selected;
        private final ItemStack[] stock;
        private final java.math.BigDecimal price;
        private final boolean buying;
        private boolean consumed;
        private final Integer requested;

        private Offer(PendingTransaction trade, Action action, ItemStack selected, Integer requested) {
            this.requested = requested;
            buying = trade.getTransactionType() == Transaction.TransactionType.BUY;
            player = trade.getClient().getUniqueId();
            block = trade.getSign().getBlock();
            owner = SignService.getOwner(trade.getSign());
            item = SignService.getItem(trade.getSign());
            priceLine = SignService.getPrice(trade.getSign());
            quantity = SignService.getQuantity(trade.getSign());
            this.action = action;
            this.selected = selected == null ? null : selected.clone();
            stock = Arrays.stream(trade.getStock()).map(ItemStack::clone).toArray(ItemStack[]::new);
            price = trade.getExactPrice();
        }

        public boolean adjustable() {
            return selected != null;
        }

        public int bundleQuantity() {
            return quantity;
        }

        public boolean buying() {
            return buying;
        }

        public ItemStack[] stock() {
            return Arrays.stream(stock).map(ItemStack::clone).toArray(ItemStack[]::new);
        }

        public java.math.BigDecimal price() {
            return price;
        }
    }

    /**
     * Build an offer. The ledger part of the validation runs off the main thread (as in
     * {@link TransactionService#submit}), so the offer arrives later: the future completes on the main
     * thread with the offer, or {@code null} when the player cannot trade here or the trade was
     * rejected (they have been told why).
     */
    public CompletableFuture<Offer> preview(Sign sign, Player player, Action action) {
        return preview(sign, player, action, null);
    }

    public CompletableFuture<Offer> preview(Sign sign, Player player, Action action, ItemStack selected) {
        return preview(sign, player, action, selected, null);
    }

    private CompletableFuture<Offer> preview(
            Sign sign, Player player, Action action, ItemStack selected, Integer requested) {
        if (!canUse(sign, player)) return CompletableFuture.completedFuture(null);
        PendingTransaction trade = requested != null
                ? transactions.prepare(sign, player, action, selected, requested)
                : selected == null
                        ? transactions.prepare(sign, player, action)
                        : transactions.prepare(sign, player, action, selected);
        if (trade == null) return CompletableFuture.completedFuture(null);
        return transactions.validateStaged(trade).thenApply(valid -> {
            if (!valid) return null;
            if (!exactInventoryItems(trade)) {
                message.send(player, "shop.purchase.metadata-conflict");
                return null;
            }
            return new Offer(trade, action, selected, requested);
        });
    }

    /** As {@link #preview}: the resized offer arrives on the main thread once the ledger has been checked. */
    public CompletableFuture<Offer> resize(Offer offer, Player player, int amount) {
        if (offer.consumed || !offer.player.equals(player.getUniqueId()) || !offer.adjustable())
            return CompletableFuture.completedFuture(null);
        if (amount < 1 || amount > config.getMaxShopAmount()) {
            message.send(player, "shop.quantity.invalid", "max", config.getMaxShopAmount());
            return CompletableFuture.completedFuture(null);
        }
        offer.consumed = true;
        if (!(offer.block.getState() instanceof Sign sign) || !unchanged(offer, sign)) {
            changed(player);
            return CompletableFuture.completedFuture(null);
        }
        return preview(sign, player, offer.action, offer.selected, amount);
    }

    private boolean unchanged(Offer offer, Sign sign) {
        return signs.isValid(sign)
                && offer.owner.equals(SignService.getOwner(sign))
                && offer.item.equals(SignService.getItem(sign))
                && offer.priceLine.equals(SignService.getPrice(sign))
                && offer.quantity == SignService.getQuantity(sign);
    }

    public boolean confirm(Offer offer, Player player) {
        if (offer.consumed || !offer.player.equals(player.getUniqueId())) return false;
        offer.consumed = true;
        if (!(offer.block.getState() instanceof Sign sign) || !canUse(sign, player)) return changed(player);
        if (!offer.owner.equals(SignService.getOwner(sign))
                || !offer.item.equals(SignService.getItem(sign))
                || !offer.priceLine.equals(SignService.getPrice(sign))
                || offer.quantity != SignService.getQuantity(sign)) {
            return changed(player);
        }
        PendingTransaction trade = offer.requested != null
                ? transactions.prepare(sign, player, offer.action, offer.selected, offer.requested)
                : offer.selected == null
                        ? transactions.prepare(sign, player, offer.action)
                        : transactions.prepare(sign, player, offer.action, offer.selected);
        if (trade == null) return false;
        // Validation, the goods and the money run in stages off the main thread; this check runs on the
        // main thread once validation has finished, so it sees the trade as it will settle, partial
        // fill included, and refuses it if it is no longer the one the player was shown.
        var result = transactions.submit(trade, validated -> {
            if ((validated.getTransactionType() == Transaction.TransactionType.BUY) != offer.buying
                    || validated.getExactPrice().compareTo(offer.price) != 0
                    || !Arrays.equals(validated.getStock(), offer.stock)
                    || !exactInventoryItems(validated)) {
                return changed(player);
            }
            return true;
        });
        // Done already (rejected up front, or run inline) means we know; otherwise it was accepted.
        return !result.isDone() || result.join();
    }

    // Configured ignored attributes can make the legacy transfer combine different metadata.
    // Refuse ambiguous inventories rather than show one item and silently transfer another.
    private boolean exactInventoryItems(PendingTransaction trade) {
        for (ItemStack expected : trade.getStock()) {
            for (org.bukkit.inventory.Inventory inventory : new org.bukkit.inventory.Inventory[] {
                trade.isUnlimitedOwner() ? null : trade.getOwnerInventory(), trade.getClientInventory()
            }) {
                if (inventory == null) continue;
                for (ItemStack actual : inventory.getContents()) {
                    if (actual != null
                            && !actual.getType().isAir()
                            && materials.equals(actual, expected)
                            && !actual.isSimilar(expected)) return false;
                }
            }
        }
        return true;
    }

    public boolean canUse(Sign sign, Player player) {
        if (!player.isOnline()
                || !player.getWorld().equals(sign.getWorld())
                || player.getLocation().distanceSquared(sign.getLocation()) > 64
                || !signs.isValid(sign)) return false;
        if (!signs.isAdminShop(sign)
                && (accounts.isOwner(player, sign)
                        || (config.isIgnoreAccessPerms() && accounts.canAccess(player, sign)))) return false;
        return !config.isCheckAccessForShopUse() || protection.canAccess(sign.getBlock(), player, true);
    }

    private boolean changed(Player player) {
        message.send(player, "shop.purchase.changed");
        return false;
    }
}
