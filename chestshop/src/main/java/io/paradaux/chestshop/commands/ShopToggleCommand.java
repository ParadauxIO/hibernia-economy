package io.paradaux.chestshop.commands;

import com.google.inject.Inject;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.BusinessAccountService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.MarketSyncService;
import io.paradaux.chestshop.services.PreviewService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.impl.ShopAccessCheck;
import io.paradaux.chestshop.utils.Permissions;
import io.paradaux.hibernia.framework.commander.annotations.Arg;
import io.paradaux.hibernia.framework.commander.annotations.Command;
import io.paradaux.hibernia.framework.commander.annotations.Description;
import io.paradaux.hibernia.framework.commander.annotations.Route;
import io.paradaux.hibernia.framework.commander.annotations.Sender;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.Set;
import java.util.function.Consumer;
import org.bukkit.Location;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * {@code /chestshop toggle …} — the owner-facing shop-display controls, split off
 * {@code /find} (which is now item-search only): whether a shop appears in
 * {@code /find} ({@code visibility}), whether its floating item preview shows for
 * everyone ({@code hologram}), and whether <em>this</em> player sees holograms at
 * all ({@code preview}). Its own handler on the {@code /chestshop} root, matching
 * the bypass/give/metrics/notify subcommand idiom. (PAR-322)
 */
@Command({"chestshop", "cs"})
public final class ShopToggleCommand implements CommandHandler {

    private final JavaPlugin plugin;
    private final MarketService marketService;
    private final MarketSyncService marketSync;
    private final SignService signService;
    private final AccountService accounts;
    private final AdminBypassService adminBypass;
    private final PreviewService previews;
    private final Message message;
    private final ShopAccessCheck accessChecks;

    @Inject
    public ShopToggleCommand(
            JavaPlugin plugin,
            MarketService marketService,
            MarketSyncService marketSync,
            SignService signService,
            AccountService accounts,
            AdminBypassService adminBypass,
            PreviewService previews,
            Message message,
            ShopAccessCheck accessChecks) {
        this.plugin = plugin;
        this.marketService = marketService;
        this.marketSync = marketSync;
        this.signService = signService;
        this.accounts = accounts;
        this.adminBypass = adminBypass;
        this.previews = previews;
        this.message = message;
        this.accessChecks = accessChecks;
    }

    /**
     * {@code /chestshop toggle visibility <true|false>} — hide or show the shop the
     * player is looking at from {@code /find} results. Owner (or admin) only.
     */
    @Route("toggle visibility <visible>")
    @Description("Show or hide the shop you're looking at in /find")
    public void toggleVisibility(@Sender CommandSender sender, @Arg("visible") boolean visible) {
        if (!(sender instanceof Player player)) {
            return;
        }
        withTargetShop(player, sign -> {
            Location l = sign.getLocation();
            whenRegistered(player, sign, () -> {
                marketService
                        .market()
                        .setShopVisibility(
                                l.getWorld().getName(), l.getBlockX(), l.getBlockY(), l.getBlockZ(), visible);
                message.send(player, "shop.visibility-set", "value", visible ? "shown" : "hidden");
            });
        });
    }

    /**
     * {@code /chestshop toggle hologram <true|false>} — show or hide the floating item
     * preview above the shop the player is looking at. Owner (or admin) only.
     */
    @Route("toggle hologram <visible>")
    @Description("Show or hide the floating item preview above the shop you're looking at")
    public void toggleHologram(@Sender CommandSender sender, @Arg("visible") boolean visible) {
        if (!(sender instanceof Player player)) {
            return;
        }
        withTargetShop(player, sign -> {
            Location l = sign.getLocation();
            String world = l.getWorld().getName();
            whenRegistered(player, sign, () -> {
                marketService.market().setShopHologram(world, l.getBlockX(), l.getBlockY(), l.getBlockZ(), visible);
                if (visible) {
                    // Re-renders from the registry row once the flag write lands, without parsing the
                    // sign's stored item code on the server thread.
                    previews.refresh(world, l.getBlockX(), l.getBlockY(), l.getBlockZ());
                } else {
                    previews.destroy(world, l.getBlockX(), l.getBlockY(), l.getBlockZ());
                }
                message.send(player, "shop.hologram-set", "value", visible ? "shown" : "hidden");
            });
        });
    }

    /**
     * {@code /chestshop toggle preview <true|false>} — whether this player sees shop
     * holograms at all. Persisted per-player.
     */
    @Route("toggle preview <visible>")
    @Description("Show or hide shop item previews for yourself")
    public void togglePreview(@Sender CommandSender sender, @Arg("visible") boolean visible) {
        if (!(sender instanceof Player player)) {
            return;
        }
        if (!marketService.enabled()) {
            message.send(player, "find.no-search");
            return;
        }
        marketService.market().setPreviewPreference(player.getUniqueId(), visible);
        previews.applyPreference(player, visible);
        message.send(player, "shop.preview-set", "value", visible ? "shown" : "hidden");
    }

    /**
     * Run {@code then} with the valid ChestShop sign the player is looking at, if they may manage it (a reason
     * is sent otherwise). Ownership as the trade path sees it (account UUID, or firm access for a business shop)
     * takes ledger reads, so it is answered on a worker; {@code then} runs on the server thread, once the block
     * has been read again and found unchanged.
     */
    private void withTargetShop(Player player, Consumer<Sign> then) {
        Block block = player.getTargetBlockExact(5);
        if (block == null || !Tag.SIGNS.isTagged(block.getType()) || !(block.getState(false) instanceof Sign sign)) {
            message.send(player, "shop.sign-target");
            return;
        }
        if (!signService.isValid(sign)) {
            message.send(player, "shop.sign-target");
            return;
        }
        String owner = SignService.getOwner(sign);
        if (adminBypass.has(player, Permissions.ADMIN)) {
            then.accept(sign);
            return;
        }
        if (!SignService.isAccountToken(owner)) {
            if (accounts.isOwner(player, sign)) then.accept(sign);
            else message.send(player, "shop.sign-no-access");
            return;
        }
        accessChecks.request(player, Set.of(owner), Set.of(BusinessAccountService.Action.STOCK), () -> {
            if (!(block.getState(false) instanceof Sign live)
                    || !signService.isValid(live)
                    || !owner.equals(SignService.getOwner(live))) {
                message.send(player, "shop.sign-target");
            } else if (accounts.isOwner(player, live)) {
                then.accept(live);
            } else {
                message.send(player, "shop.sign-no-access");
            }
        });
    }

    /**
     * Make sure the shop has a registry row for the toggle to land on, then run {@code toggle} on
     * the main thread: the flag writes are plain UPDATEs, so on a shop that was never registered
     * they would store nothing while still reporting success. The row is resolved off the main
     * thread (PAR-586), and the flag writes queue behind it.
     */
    private void whenRegistered(Player player, Sign sign, Runnable toggle) {
        if (!marketService.enabled()) {
            message.send(player, "find.no-search");
            return;
        }
        var _ = marketSync
                .registerShop(sign)
                .thenAccept(registered -> plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (!registered) {
                        message.send(player, "shop.not-registered");
                    } else {
                        toggle.run();
                    }
                }));
    }
}
