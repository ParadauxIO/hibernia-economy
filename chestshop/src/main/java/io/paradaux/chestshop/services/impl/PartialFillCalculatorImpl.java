package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_SPACE_IN_INVENTORY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.NOT_ENOUGH_STOCK_IN_INVENTORY;
import static io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome.SHOP_DOES_NOT_HAVE_ENOUGH_MONEY;
import static io.paradaux.chestshop.model.Transaction.TransactionType.BUY;
import static io.paradaux.chestshop.model.Transaction.TransactionType.SELL;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.MaterialService;
import io.paradaux.chestshop.services.PartialFillCalculator;
import io.paradaux.chestshop.utils.InventoryUtil;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

/**
 * Resizes a partial fill: when the buyer/shop can't afford, stock, or hold the full amount, scale
 * the stock + price down to what actually fits (cancelling if nothing does). The money math is the
 * exact spot a scale/rounding/off-by-one slip would leak or destroy currency, so
 * {@link #scalePrice}/{@link #roundedToZero}/{@link #getAmountOfAffordableItems} are package-private
 * and unit-tested directly (ADT-138). Extracted from TransactionServiceImpl (PAR-317).
 */
@Singleton
public class PartialFillCalculatorImpl implements PartialFillCalculator {

    private final EconomyService economy;
    private final InventoryService inventoryService;
    private final MaterialService materialService;
    private final ChestShopConfiguration config;

    @Inject
    PartialFillCalculatorImpl(
            EconomyService economy,
            InventoryService inventoryService,
            MaterialService materialService,
            ChestShopConfiguration config) {
        this.economy = economy;
        this.inventoryService = inventoryService;
        this.materialService = materialService;
        this.config = config;
    }

    @Override
    public void adjustBuy(PendingTransaction ctx) {
        if (ctx.isCancelled() || ctx.getTransactionType() != BUY) {
            return;
        }
        int itemCount = InventoryUtil.countItems(ctx.getStock());
        if (itemCount <= 0) {
            return;
        }
        BigDecimal pricePerItem = unitPrice(ctx, itemCount);
        buyFunds(ctx, pricePerItem, itemCount);
        buyStock(ctx, pricePerItem);
        buySpace(ctx, pricePerItem);
    }

    @Override
    public void adjustBuyEconomy(PendingTransaction ctx) {
        if (ctx.isCancelled() || ctx.getTransactionType() != BUY) {
            return;
        }
        int itemCount = InventoryUtil.countItems(ctx.getStock());
        if (itemCount <= 0) {
            return;
        }
        buyFunds(ctx, unitPrice(ctx, itemCount), itemCount);
    }

    @Override
    public void adjustBuyWorld(PendingTransaction ctx) {
        if (ctx.isCancelled() || ctx.getTransactionType() != BUY) {
            return;
        }
        int itemCount = InventoryUtil.countItems(ctx.getStock());
        if (itemCount <= 0) {
            return;
        }
        BigDecimal pricePerItem = unitPrice(ctx, itemCount);
        buyStock(ctx, pricePerItem);
        buySpace(ctx, pricePerItem);
    }

    /** The per-item price every partial-fill step scales from: fixed once per trade, never re-derived. */
    private static BigDecimal unitPrice(PendingTransaction ctx, int itemCount) {
        BigDecimal fixed = ctx.getPartialUnitPrice();
        if (fixed != null) {
            return fixed;
        }
        BigDecimal derived = ctx.getExactPrice().divide(BigDecimal.valueOf(itemCount), MathContext.DECIMAL128);
        ctx.setPartialUnitPrice(derived);
        return derived;
    }

    private void buyFunds(PendingTransaction ctx, BigDecimal pricePerItem, int itemCount) {
        Player client = ctx.getClient();
        if (economy.hasFunds(client.getUniqueId(), ctx.getExactPrice())) {
            return;
        }
        BigDecimal walletMoney = economy.getBalance(client.getUniqueId());
        int amountAffordable = getAmountOfAffordableItems(walletMoney, pricePerItem, itemCount);
        if (amountAffordable < 1) {
            ctx.setCancelled(CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY);
            return;
        }
        BigDecimal scaled = scalePrice(pricePerItem, amountAffordable);
        if (roundedToZero(pricePerItem, scaled)) {
            ctx.setCancelled(CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY);
            return;
        }
        ctx.setExactPrice(scaled);
        ctx.setStock(getCountedItemStack(ctx.getStock(), amountAffordable));
    }

    private void buyStock(PendingTransaction ctx, BigDecimal pricePerItem) {
        if (ctx.isCancelled()
                || ctx.isUnlimitedOwner()
                || inventoryService.hasItems(ctx.getStock(), ctx.getOwnerInventory())) {
            return;
        }
        ItemStack[] itemsHad = getItems(ctx.getStock(), ctx.getOwnerInventory());
        int possessed = InventoryUtil.countItems(itemsHad);
        if (possessed <= 0) {
            ctx.setCancelled(NOT_ENOUGH_STOCK_IN_CHEST);
            return;
        }
        BigDecimal scaled = scalePrice(pricePerItem, possessed);
        if (roundedToZero(pricePerItem, scaled)) {
            ctx.setCancelled(NOT_ENOUGH_STOCK_IN_CHEST);
            return;
        }
        ctx.setExactPrice(scaled);
        ctx.setStock(itemsHad);
    }

    private void buySpace(PendingTransaction ctx, BigDecimal pricePerItem) {
        if (ctx.isCancelled() || inventoryService.fits(ctx.getStock(), ctx.getClientInventory())) {
            return;
        }
        ItemStack[] itemsFit = getItemsThatFit(ctx.getStock(), ctx.getClientInventory());
        int possessed = InventoryUtil.countItems(itemsFit);
        if (possessed <= 0) {
            ctx.setCancelled(NOT_ENOUGH_SPACE_IN_INVENTORY);
            return;
        }
        BigDecimal scaled = scalePrice(pricePerItem, possessed);
        if (roundedToZero(pricePerItem, scaled)) {
            ctx.setCancelled(NOT_ENOUGH_SPACE_IN_INVENTORY);
            return;
        }
        ctx.setExactPrice(scaled);
        ctx.setStock(itemsFit);
    }

    @Override
    public void adjustSell(PendingTransaction ctx) {
        if (ctx.isCancelled() || ctx.getTransactionType() != SELL) {
            return;
        }
        int itemCount = InventoryUtil.countItems(ctx.getStock());
        if (itemCount <= 0) {
            return;
        }
        BigDecimal pricePerItem = unitPrice(ctx, itemCount);
        sellFunds(ctx, pricePerItem, itemCount);
        sellStock(ctx, pricePerItem);
        sellSpace(ctx, pricePerItem);
    }

    @Override
    public void adjustSellEconomy(PendingTransaction ctx) {
        if (ctx.isCancelled() || ctx.getTransactionType() != SELL) {
            return;
        }
        int itemCount = InventoryUtil.countItems(ctx.getStock());
        if (itemCount <= 0) {
            return;
        }
        sellFunds(ctx, unitPrice(ctx, itemCount), itemCount);
    }

    @Override
    public void adjustSellWorld(PendingTransaction ctx) {
        if (ctx.isCancelled() || ctx.getTransactionType() != SELL) {
            return;
        }
        int itemCount = InventoryUtil.countItems(ctx.getStock());
        if (itemCount <= 0) {
            return;
        }
        BigDecimal pricePerItem = unitPrice(ctx, itemCount);
        sellStock(ctx, pricePerItem);
        sellSpace(ctx, pricePerItem);
    }

    private void sellFunds(PendingTransaction ctx, BigDecimal pricePerItem, int itemCount) {
        UUID owner = ctx.getOwnerAccount().getUuid();
        if (!economy.isOwnerEconomicallyActive(ctx.isUnlimitedOwner())
                || economy.hasFunds(owner, ctx.getExactPrice())) {
            return;
        }
        BigDecimal walletMoney = economy.getBalance(owner);
        int amountAffordable = getAmountOfAffordableItems(walletMoney, pricePerItem, itemCount);
        if (amountAffordable < 1) {
            ctx.setCancelled(SHOP_DOES_NOT_HAVE_ENOUGH_MONEY);
            return;
        }
        BigDecimal scaled = scalePrice(pricePerItem, amountAffordable);
        if (roundedToZero(pricePerItem, scaled)) {
            ctx.setCancelled(SHOP_DOES_NOT_HAVE_ENOUGH_MONEY);
            return;
        }
        ctx.setExactPrice(scaled);
        ctx.setStock(getCountedItemStack(ctx.getStock(), amountAffordable));
    }

    private void sellStock(PendingTransaction ctx, BigDecimal pricePerItem) {
        if (ctx.isCancelled() || inventoryService.hasItems(ctx.getStock(), ctx.getClientInventory())) {
            return;
        }
        ItemStack[] itemsHad = getItems(ctx.getStock(), ctx.getClientInventory());
        int possessed = InventoryUtil.countItems(itemsHad);
        if (possessed <= 0) {
            ctx.setCancelled(NOT_ENOUGH_STOCK_IN_INVENTORY);
            return;
        }
        BigDecimal scaled = scalePrice(pricePerItem, possessed);
        if (roundedToZero(pricePerItem, scaled)) {
            ctx.setCancelled(NOT_ENOUGH_STOCK_IN_INVENTORY);
            return;
        }
        ctx.setExactPrice(scaled);
        ctx.setStock(itemsHad);
    }

    private void sellSpace(PendingTransaction ctx, BigDecimal pricePerItem) {
        if (ctx.isCancelled()
                || ctx.isUnlimitedOwner()
                || inventoryService.fits(ctx.getStock(), ctx.getOwnerInventory())) {
            return;
        }
        ItemStack[] itemsFit = getItemsThatFit(ctx.getStock(), ctx.getOwnerInventory());
        int possessed = InventoryUtil.countItems(itemsFit);
        if (possessed <= 0) {
            ctx.setCancelled(NOT_ENOUGH_SPACE_IN_CHEST);
            return;
        }
        BigDecimal scaled = scalePrice(pricePerItem, possessed);
        if (roundedToZero(pricePerItem, scaled)) {
            ctx.setCancelled(NOT_ENOUGH_SPACE_IN_CHEST);
            return;
        }
        ctx.setExactPrice(scaled);
        ctx.setStock(itemsFit);
    }

    BigDecimal scalePrice(BigDecimal pricePerItem, int count) {
        return pricePerItem.multiply(new BigDecimal(count)).setScale(config.getPricePrecision(), RoundingMode.HALF_UP);
    }

    /** A positive per-item price that scales to zero means the partial amount is unaffordable. */
    static boolean roundedToZero(BigDecimal pricePerItem, BigDecimal scaled) {
        return pricePerItem.compareTo(BigDecimal.ZERO) > 0 && scaled.compareTo(BigDecimal.ZERO) == 0;
    }

    static int getAmountOfAffordableItems(BigDecimal walletMoney, BigDecimal pricePerItem, int cap) {
        // The wallet can be effectively unbounded (getBalance returns Double.MAX_VALUE for an
        // unlimited server-less admin shop), so the quotient can far exceed Integer.MAX_VALUE.
        // intValueExact() would throw ArithmeticException and abort the trade on the main thread.
        // The affordable amount is only ever used to scale the fill down, so it never needs to
        // exceed the requested item count — clamp to that cap before converting to int.
        // A free item (ALLOW_FREE_SHOPS) is always affordable, and must not divide by zero.
        if (pricePerItem.signum() == 0) {
            return cap;
        }
        BigDecimal affordable =
                walletMoney.divide(pricePerItem, 0, RoundingMode.FLOOR).min(BigDecimal.valueOf(cap));
        return affordable.intValue();
    }

    private ItemStack[] getItems(ItemStack[] stock, Inventory inventory) {
        List<ItemStack> toReturn = new LinkedList<>();
        for (Map.Entry<ItemStack, Integer> entry :
                inventoryService.getItemCounts(stock).entrySet()) {
            int amount = inventoryService.getAmount(entry.getKey(), inventory);
            Collections.addAll(
                    toReturn, inventoryService.getItemStacked(entry.getKey(), Math.min(amount, entry.getValue())));
        }
        return toReturn.toArray(new ItemStack[0]);
    }

    private ItemStack[] getCountedItemStack(ItemStack[] stock, int numberOfItems) {
        int left = numberOfItems;
        LinkedList<ItemStack> stacks = new LinkedList<>();

        for (ItemStack stack : stock) {
            int count = stack.getAmount();
            ItemStack toAdd;
            if (left > count) {
                toAdd = stack;
                left -= count;
            } else {
                ItemStack clone = stack.clone();
                clone.setAmount(left);
                toAdd = clone;
                left = 0;
            }

            boolean added = false;
            int maxStackSize = inventoryService.getMaxStackSize(stack);
            for (ItemStack iStack : stacks) {
                if (iStack.getAmount() < maxStackSize && materialService.equals(toAdd, iStack)) {
                    int newAmount = iStack.getAmount() + toAdd.getAmount();
                    if (newAmount > maxStackSize) {
                        iStack.setAmount(maxStackSize);
                        toAdd.setAmount(newAmount - maxStackSize);
                    } else {
                        iStack.setAmount(newAmount);
                        added = true;
                    }
                    break;
                }
            }

            if (!added) {
                Collections.addAll(stacks, inventoryService.getItemsStacked(toAdd));
            }
            if (left <= 0) {
                break;
            }
        }
        return stacks.toArray(new ItemStack[0]);
    }

    private ItemStack[] getItemsThatFit(ItemStack[] stock, Inventory inventory) {
        List<ItemStack> resultStock = new LinkedList<>();
        int emptySlots = InventoryUtil.countEmpty(inventory);

        for (Map.Entry<ItemStack, Integer> entry :
                inventoryService.getItemCounts(stock).entrySet()) {
            ItemStack item = entry.getKey();
            int amount = entry.getValue();
            int maxStackSize = inventoryService.getMaxStackSize(item);
            int free = 0;
            // Storage slots only, like countEmpty()/fits() and the addItem() that
            // delivers the goods: a player's armour/off-hand stack is not room the
            // delivery can use, and counting it sized (and priced) fills that then
            // failed at transfer.
            for (ItemStack itemInInventory : InventoryUtil.getStorageContents(inventory)) {
                if (materialService.equals(item, itemInInventory) && itemInInventory != null) {
                    free += (maxStackSize - itemInInventory.getAmount()) % maxStackSize;
                }
            }

            if (free == 0 && emptySlots == 0) {
                continue;
            }

            if (amount > free) {
                if (emptySlots > 0) {
                    int requiredSlots = (int) Math.ceil(((double) amount - free) / maxStackSize);
                    if (requiredSlots <= emptySlots) {
                        emptySlots = emptySlots - requiredSlots;
                    } else {
                        amount = free + maxStackSize * emptySlots;
                        emptySlots = 0;
                    }
                } else {
                    amount = free;
                }
            }
            Collections.addAll(resultStock, inventoryService.getItemStacked(item, amount));
        }
        return resultStock.toArray(new ItemStack[0]);
    }
}
