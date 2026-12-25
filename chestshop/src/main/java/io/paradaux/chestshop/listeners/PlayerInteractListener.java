package io.paradaux.chestshop.listeners;

import static io.paradaux.chestshop.services.SignService.*;
import static io.paradaux.chestshop.utils.BlockUtil.getState;
import static io.paradaux.chestshop.utils.BlockUtil.isSign;
import static io.paradaux.chestshop.utils.Permissions.OTHER_NAME_CREATE;

import com.google.inject.Inject;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.InfoService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopClickService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.utils.*;
import io.paradaux.chestshop.utils.MaterialUtil;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.chestshop.utils.SignText;
import io.paradaux.chestshop.utils.StringUtil;
import io.paradaux.hibernia.framework.i18n.Message;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.block.Block;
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
 * Routes clicks on shop signs and shop containers. Everything that needs the ledger (who owns the shop,
 * who may open it, the trade itself) is {@link ShopClickService}'s, which keeps it off the main thread.
 *
 * @author Acrobot
 */
@Slf4j
public class PlayerInteractListener implements Listener {
    @Inject
    private ShopAccessListener accessListener;

    private final InfoService info;
    private final AccountService accounts;
    private final ItemService items;
    private final Message message;
    private final ProtectionService protection;
    private final ChestShopConfiguration config;
    private final SignService signService;
    private final ShopBlockService shopBlockService;

    private final AdminBypassService adminBypass;
    private final ShopClickService clicks;

    @Inject
    public PlayerInteractListener(
            InfoService info,
            AccountService accounts,
            ItemService items,
            Message message,
            ProtectionService protection,
            ChestShopConfiguration config,
            SignService signService,
            ShopBlockService shopBlockService,
            AdminBypassService adminBypass,
            ShopClickService clicks) {
        this.clicks = clicks;
        this.adminBypass = adminBypass;
        this.info = info;
        this.accounts = accounts;
        this.items = items;
        this.message = message;
        this.protection = protection;
        this.config = config;
        this.signService = signService;
        this.shopBlockService = shopBlockService;
    }

    /** Run after earlier protection listeners, before vanilla opens the inventory. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onContainer(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null || !config.isUseBuiltInProtection() || !shopBlockService.couldBeShopContainer(block)) return;
        Sign sign = shopBlockService.getConnectedSign(block);
        if (sign == null) return;
        Player player = event.getPlayer();
        if (accessListener.deferContainer(event, block, sign, live -> canView(player, block, live))) return;
        if (!canView(player, block, sign)) event.setCancelled(true);
    }

    private boolean canView(Player player, Block block, Sign sign) {
        boolean external = config.isTurnOffDefaultProtectionWhenProtectedExternally();
        if (protection.canView(block, player, external)) return true;
        if (adminBypass.has(player, Permissions.SHOPINFO)) info.showShopInfo(player, sign);
        else if (!external) message.send(player, "chestshop.ACCESS_DENIED", "prefix", "");
        else return true;
        return false;
    }

    /** Fill the sign's item line from the held item, or say why not. Returns whether the click was consumed. */
    private boolean autofill(Player player, Block block, Sign sign) {
        if (accounts.hasPermission(player, OTHER_NAME_CREATE, sign)) {
            ItemStack item = player.getInventory().getItemInMainHand();
            if (!MaterialUtil.isEmpty(item)) {
                var refusal = items.claimRegistration(player.getUniqueId(), item);
                if (refusal.isPresent()) {
                    message.send(player, refusal.get().messageKey());
                    return true;
                }
                String itemCode;
                try {
                    itemCode = items.registerSignName(item);
                } catch (IllegalArgumentException e) {
                    message.send(player, "chestshop.ITEM_NAME_ERROR");
                    log.error("Error while generating shop sign item name", e);
                    return true;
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
                return false;
            }
            return true;
        }
        message.send(player, "chestshop.ACCESS_DENIED");
        return false;
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (block == null) return;

        Action action = event.getAction();
        Player player = event.getPlayer();

        if (!isSign(block)) return;

        Sign sign = (Sign) getState(block, false);
        if (!signService.isValid(sign)) {
            return;
        }

        if (config.isAllowAutoItemFill()
                && StringUtil.stripColourCodes(SignService.getItem(sign)).equals(AUTOFILL_CODE)) {
            String owner = SignService.getOwner(sign);
            if (SignService.isAccountToken(owner) && accessListener.needsLookup(player, owner)) {
                // A firm or government sign needs ledger reads to answer, so they run on a worker, behind
                // the same per-player throttle as a trade click, and the fill resumes once they are back.
                if (!MaterialUtil.isEmpty(player.getInventory().getItemInMainHand())) event.setCancelled(true);
                if (clicks.admit(player)) {
                    accessListener.deferAutofill(player, block, sign, live -> {
                        autofill(player, block, live);
                    });
                }
                return;
            }
            if (autofill(player, block, sign)) event.setCancelled(true);
            return;
        }

        // Whether the clicker owns this shop, may open it or is just a customer takes live ledger reads,
        // which cannot happen on this thread (PAR-590). So the click is cancelled up front, in every case
        // the handler could once cancel it and in the ones it once let through (editing or dyeing one's own
        // sign, sneaking), and the service finishes the job once the answer is back: reopening the
        // editor, applying the dye, opening the chest, refusing, or trading.
        //
        // Left-clicks are the exception. Cancelling one stops the player mining the block, which would
        // stop owners breaking their own shop sign by hand. A left-click on its own changes nothing, and
        // actually breaking the sign raises a BlockBreakEvent, where SignBreakListener refuses anyone
        // without access. So vanilla mining carries on, and the click still goes to the service, which
        // sells for a customer and does nothing for the owner.
        if (action != Action.LEFT_CLICK_BLOCK) {
            event.setCancelled(true);
        }
        clicks.click(player, block, sign, action);
    }
}
