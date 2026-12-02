package io.paradaux.chestshop.listeners;

import static io.paradaux.chestshop.services.SignService.*;
import static io.paradaux.chestshop.utils.BlockUtil.getState;
import static io.paradaux.chestshop.utils.BlockUtil.isSign;
import static io.paradaux.chestshop.utils.Permissions.OTHER_NAME_CREATE;
import static org.bukkit.event.block.Action.LEFT_CLICK_BLOCK;
import static org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK;

import com.google.inject.Inject;
import io.paradaux.chestshop.dialogs.ShopVariantsMenu;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.InfoService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopVariantsService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.TransactionService;
import io.paradaux.chestshop.services.WildcardItems;
import io.paradaux.chestshop.utils.*;
import io.paradaux.chestshop.utils.BlockUtil;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.chestshop.utils.SignText;
import io.paradaux.chestshop.utils.StringUtil;
import io.paradaux.hibernia.framework.curator.MenuManager;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.Map;
import java.util.WeakHashMap;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.GameMode;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;

/**
 * @author Acrobot
 */
@Slf4j
public class PlayerInteractListener implements Listener {

    /**
     * Per-player timestamp of the last shop-trade click, used to throttle the
     * expensive trade resolution below (ADT-44). Main-thread only, so a plain
     * {@link WeakHashMap} is safe; weak keys let logged-out players' entries be
     * collected without an explicit quit handler.
     */
    private static final Map<Player, Long> LAST_TRADE_CLICK = new WeakHashMap<>();

    private final TransactionService transactions;
    private final InfoService info;
    private final AccountService accounts;
    private final ItemService items;
    private final Message message;
    private final ProtectionService protection;
    private final ChestShopConfiguration config;
    private final SignService signService;
    private final ShopBlockService shopBlockService;

    private final AdminBypassService adminBypass;
    private final MenuManager menus;
    private final ShopVariantsService variants;
    private final EconomyService economy;

    @Inject
    public PlayerInteractListener(
            TransactionService transactions,
            InfoService info,
            AccountService accounts,
            ItemService items,
            Message message,
            ProtectionService protection,
            ChestShopConfiguration config,
            SignService signService,
            ShopBlockService shopBlockService,
            AdminBypassService adminBypass,
            MenuManager menus,
            ShopVariantsService variants,
            EconomyService economy) {
        this.variants = variants;
        this.economy = economy;
        this.menus = menus;
        this.adminBypass = adminBypass;
        this.transactions = transactions;
        this.info = info;
        this.accounts = accounts;
        this.items = items;
        this.message = message;
        this.protection = protection;
        this.config = config;
        this.signService = signService;
        this.shopBlockService = shopBlockService;
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null) return;

        Action action = event.getAction();
        Player player = event.getPlayer();

        if (config.isUseBuiltInProtection() && shopBlockService.couldBeShopContainer(block)) {
            Sign sign = shopBlockService.getConnectedSign(block);
            if (sign != null) {

                if (!protection.canView(block, player, config.isTurnOffDefaultProtectionWhenProtectedExternally())) {
                    if (adminBypass.has(player, Permissions.SHOPINFO)) {
                        info.showShopInfo(player, sign);
                        event.setCancelled(true);
                    } else if (!config.isTurnOffDefaultProtectionWhenProtectedExternally()) {
                        message.send(player, "chestshop.ACCESS_DENIED", "prefix", "");
                        event.setCancelled(true);
                    }
                }

                return;
            }
        }

        if (!isSign(block)) return;

        Sign sign = (Sign) getState(block, false);
        if (!signService.isValid(sign)) {
            return;
        }

        if (config.isAllowAutoItemFill()
                && StringUtil.stripColourCodes(SignService.getItem(sign)).equals(AUTOFILL_CODE)) {
            if (accounts.hasPermission(player, OTHER_NAME_CREATE, sign)) {
                ItemStack item = player.getInventory().getItemInMainHand();
                if (!MaterialUtil.isEmpty(item)) {
                    event.setCancelled(true);
                    String itemCode;
                    try {
                        itemCode = items.getSignName(item);
                    } catch (IllegalArgumentException e) {
                        message.send(player, "chestshop.ITEM_NAME_ERROR");
                        log.error("Error while generating shop sign item name", e);
                        return;
                    }
                    String[] lines = sign.getLines();
                    lines[ITEM_LINE] = itemCode;

                    SignChangeEvent changeEvent = new SignChangeEvent(block, player, lines);
                    io.paradaux.chestshop.ChestShop.callEvent(changeEvent);
                    if (!changeEvent.isCancelled()) {
                        for (byte i = 0; i < changeEvent.getLines().length; ++i) {
                            String line = SignText.getLine(changeEvent, i);
                            SignText.setLine(sign, i, line != null ? line : "");
                        }
                        sign.update();
                    }
                } else {
                    message.send(player, "chestshop.NO_ITEM_IN_HAND");
                }
            } else {
                message.send(player, "chestshop.ACCESS_DENIED");
            }
            return;
        }

        boolean notAllowedToTrade =
                accounts.isOwner(player, sign) || (config.isIgnoreAccessPerms() && accounts.canAccess(player, sign));
        if (notAllowedToTrade
                && player.getInventory().getItemInMainHand().getType().name().contains("SIGN")
                && action == RIGHT_CLICK_BLOCK) {
            // Allow editing of sign (if supported)
            return;
        } else if ((player.getInventory().getItemInMainHand().getType().name().endsWith("DYE")
                        || player.getInventory()
                                .getItemInMainHand()
                                .getType()
                                .name()
                                .endsWith("INK_SAC"))
                && action == RIGHT_CLICK_BLOCK) {
            if (notAllowedToTrade && config.isSignDying()) {
                return;
            } else {
                event.setCancelled(true);
            }
        }

        if (notAllowedToTrade && accounts.canAccess(player, sign) && !signService.isAdminShop(sign)) {
            if (config.isAllowSignChestOpen()
                    && !(config.isIgnoreCreativeMode() && player.getGameMode() == GameMode.CREATIVE)) {
                if (player.isSneaking()
                        || player.isInsideVehicle()
                        || (config.isAllowLeftClickDestroying() && action == LEFT_CLICK_BLOCK)) {
                    return;
                }
                event.setCancelled(true);
                showChestGUI(player, block, sign);
                return;
            }
            // don't allow owners or people with access to buy/sell at this shop. A shop whose firm
            // wallet was archived says so instead (PAR-584): once unlinked, its access rules no longer
            // describe why it can't trade.
            message.send(
                    player,
                    isClosedShop(sign) ? "chestshop.SHOP_ACCOUNT_CLOSED" : "chestshop.TRADE_DENIED_ACCESS_PERMS");
            if (action == RIGHT_CLICK_BLOCK) {
                // don't allow editing
                event.setCancelled(true);
            }
            return;
        }

        if (action == RIGHT_CLICK_BLOCK) {
            event.setCancelled(true);
        } else if (action == LEFT_CLICK_BLOCK
                && !config.isTurnOffSignProtection()
                && !accounts.canAccess(player, sign)) {
            event.setCancelled(true);
        }

        if (config.isCheckAccessForShopUse() && !protection.canAccess(block, player, true)) {
            message.send(player, "chestshop.TRADE_DENIED");
            return;
        }

        // Throttle per player BEFORE the expensive trade resolution. The prep
        // below dispatches AccountQuery/AccountCheck/ItemParse events and scans
        // inventories; an auto-clicker would otherwise force that work (and a
        // DB/economy round-trip) every tick. The old SpamClickProtector only
        // cancelled the already-built PendingTransaction, i.e. after the cost
        // was already paid (ADT-44).
        long now = System.currentTimeMillis();
        Long lastClick = LAST_TRADE_CLICK.get(player);
        if (lastClick != null && (now - lastClick) < config.getShopInteractionInterval()) {
            return;
        }
        LAST_TRADE_CLICK.put(player, now);

        if (WildcardItems.isPattern(SignService.getItem(sign))) {
            var selection = variants.choices(sign, player, action);
            if (selection != null) menus.open(player, ShopVariantsMenu.class, selection);
            return;
        }
        PendingTransaction pEvent = transactions.prepare(sign, player, action);
        if (pEvent == null) return;

        transactions.validate(pEvent);
        if (pEvent.isCancelled()) return;

        Transaction tEvent = new Transaction(pEvent, sign);
        transactions.process(tEvent);
    }

    private boolean isClosedShop(Sign sign) {
        Account owner = accounts.resolveAccount(SignService.getOwner(sign));
        return owner != null && economy.isClosedBusinessAccount(owner.getUuid());
    }

    private void showChestGUI(Player player, Block signBlock, Sign sign) {
        Container container = shopBlockService.findConnectedContainer(sign);

        if (container == null) {
            message.send(player, "chestshop.NO_CHEST_DETECTED");
            return;
        }

        if (!protection.canAccess(player, signBlock)) {
            return;
        }

        if (!protection.canAccess(player, container.getBlock())) {
            return;
        }

        BlockUtil.openBlockGUI(container, player);
    }
}
