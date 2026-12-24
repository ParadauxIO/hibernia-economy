package io.paradaux.chestshop.listeners;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.BusinessAccountService.Action;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.impl.ShopAccessCheck;
import io.paradaux.chestshop.utils.BlockUtil;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;

/** Suspend local business interactions while the ledger is read. Replay through normal protection. */
@Singleton
public final class ShopAccessListener implements Listener {
    private final ShopAccessCheck checks;
    private final ShopBlockService blocks;
    private final SignService signs;
    private final ChestShopConfiguration config;

    @Inject
    public ShopAccessListener(
            ShopAccessCheck checks, ShopBlockService blocks, SignService signs, ChestShopConfiguration config) {
        this.checks = checks;
        this.blocks = blocks;
        this.signs = signs;
        this.config = config;
    }

    private boolean needsLookup(Player p, String name) {
        return SignService.isAccountToken(name) && !checks.resolving(name, p.getUniqueId());
    }

    // Only physical player actions can be resumed. Remote plugins issuing synchronous synthetic
    // events retain the original protection path and control of the actual block change.
    private static boolean nearby(Player p, Block b) {
        return p.getWorld().equals(b.getWorld())
                && BlockUtil.isLoaded(b)
                && p.getEyeLocation().distanceSquared(b.getLocation().add(.5, .5, .5)) <= 36;
    }

    private record Target(Block block, String data, Block other, Block sign, List<String> lines) {
        static Target capture(Block block, Sign sign) {
            return new Target(
                    block,
                    block.getBlockData().getAsString(),
                    BlockUtil.findNeighbor(block),
                    sign.getBlock(),
                    List.of(sign.getLines()));
        }

        boolean unchanged(Player player) {
            return nearby(player, block)
                    && BlockUtil.isLoaded(sign)
                    && data.equals(block.getBlockData().getAsString())
                    && Objects.equals(other, BlockUtil.findNeighbor(block))
                    && sign.getState(false) instanceof Sign live
                    && lines.equals(List.of(live.getLines()));
        }
    }

    public boolean deferContainer(
            PlayerInteractEvent event, Block block, Sign sign, java.util.function.Predicate<Sign> allowed) {
        Player player = event.getPlayer();
        String owner = SignService.getOwner(sign);
        if (!needsLookup(player, owner) || !nearby(player, block)) return false;
        // A left click cannot open the inventory. The break event has its own destroy check.
        if (event.getAction() == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK) return true;
        if (event.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return false;
        event.setCancelled(true);
        if (event.getHand() == EquipmentSlot.OFF_HAND) return true;
        Target target = Target.capture(block, sign);
        var hand = player.getInventory().getItemInMainHand().clone();
        checks.request(player, Set.of(owner), Set.of(Action.STOCK), () -> {
            if (!target.unchanged(player) || !hand.equals(player.getInventory().getItemInMainHand())) return;
            Sign live = blocks.getConnectedSign(block);
            if (live == null || !target.sign().equals(live.getBlock())) return;
            if (!allowed.test(live) || !target.unchanged(player)) return;
            if (!(block.getState(false) instanceof Container chest) || chest.isLocked()) return;
            if (target.other() != null
                    && (!(target.other().getState(false) instanceof Container other) || other.isLocked())) return;
            BlockUtil.openBlockGUI(chest, player);
        });
        return true;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        Player player = event.getPlayer();
        Sign sign;
        if (BlockUtil.isSignType(block.getType())) {
            if (!(block.getState(false) instanceof Sign s) || !signs.isValid(s)) return;
            sign = s;
        } else if (config.isUseBuiltInProtection() && blocks.couldBeShopContainer(block)) {
            sign = blocks.getConnectedSign(block);
            if (sign == null) return;
        } else return;
        String owner = SignService.getOwner(sign);
        if (!needsLookup(player, owner) || !nearby(player, block)) return;
        event.setCancelled(true);
        Target target = Target.capture(block, sign);
        var tool = player.getInventory().getItemInMainHand().clone();
        checks.request(player, Set.of(owner), Set.of(Action.DESTROY), () -> {
            if (target.unchanged(player) && tool.equals(player.getInventory().getItemInMainHand()))
                player.breakBlock(block);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEdit(SignChangeEvent event) {
        Player player = event.getPlayer();
        Block block = event.getBlock();
        if (event.getSide() != Side.FRONT || !nearby(player, block) || !(block.getState() instanceof Sign sign)) return;
        Set<String> names = new HashSet<>();
        if (signs.isValid(sign)) names.add(SignService.getOwner(sign));
        names.add(SignService.getOwner(event.getLines()));
        names.removeIf(name -> !needsLookup(player, name));
        if (names.isEmpty()) return;
        event.setCancelled(true);
        Target target = Target.capture(block, sign);
        var lines = List.copyOf(event.lines());
        checks.request(player, names, EnumSet.allOf(Action.class), () -> {
            if (!target.unchanged(player) || !(block.getState() instanceof Sign live) || live.isWaxed()) return;
            var replay = new SignChangeEvent(block, player, new ArrayList<>(lines), Side.FRONT);
            if (!replay.callEvent() || !target.unchanged(player)) return;
            for (int i = 0; i < 4; i++) live.getSide(Side.FRONT).line(i, replay.line(i));
            live.update();
        });
    }
}
