package io.paradaux.chestshop.services.impl;

import static org.bukkit.event.block.Action.LEFT_CLICK_BLOCK;
import static org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.chestshop.dialogs.ShopVariantsMenu;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopClickService;
import io.paradaux.chestshop.services.ShopVariantsService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.TradeScheduler;
import io.paradaux.chestshop.services.TransactionService;
import io.paradaux.chestshop.services.WildcardItems;
import io.paradaux.chestshop.utils.BlockUtil;
import io.paradaux.hibernia.framework.curator.MenuManager;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.Map;
import java.util.WeakHashMap;
import lombok.extern.slf4j.Slf4j;
import org.bukkit.DyeColor;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.ItemStack;

/**
 * The staged handling of a click on a shop sign (PAR-590).
 *
 * <ol>
 *   <li><b>main</b>, in {@link #click}: throttle, then snapshot everything the decision needs from the
 *       world (the sign's lines, the held item, sneaking, game mode) and queue the click;
 *   <li><b>async</b>, in {@link #decide}: the live ledger reads. Who owns the shop, whether the clicker
 *       may open it, whether its firm wallet is closed, and the owner account a trade will need. Nothing
 *       here touches Bukkit state;
 *   <li><b>main</b>, in {@link #apply}: with the player still online, near and the sign unchanged, carry
 *       the verdict out.
 * </ol>
 *
 * <p>Ordering: clicks go through a {@link TradeFlights} of their own, the same guard the trade queue uses,
 * and a click leaves it only after its trade has been handed to the trade queue. So a player's clicks (and
 * a shop's) reach {@link TransactionService#submit} in click order however long each ledger read takes,
 * and the trade queue keeps them in that order from there. A click's access is read when its turn comes,
 * so a permission revoked between two clicks is seen by the second.
 */
@Singleton
@Slf4j
public class ShopClickServiceImpl implements ShopClickService {

    /** The reach, squared, within which a click is still acted on once its answer is back. */
    private static final double REACH_SQUARED = 64;

    /** What the clicker's role makes of the click. */
    private enum Kind {
        /** An owner holding a sign: let them edit it. */
        EDIT_SIGN,
        /** An owner holding a dye or ink: colour the sign. */
        DYE,
        /** An owner or staff member the click is left to (sneaking, in a vehicle, breaking the sign). */
        NOTHING,
        /** An owner or staff member: open the shop's chest. */
        CHEST,
        /** An owner or staff member who may not trade or open the chest here: say why. */
        DENIED,
        /** A customer, or anyone the shop does not recognise as staff: trade. */
        TRADE,
        /** The ledger could not be read. */
        FAILED
    }

    /** What the worker decided; {@code closed} only means something for {@link Kind#DENIED}. */
    private record Verdict(Kind kind, Account owner, boolean closed) {
        static Verdict of(Kind kind) {
            return new Verdict(kind, null, false);
        }
    }

    /** One click as the main thread saw it. */
    private record Click(
            Player player,
            Block block,
            java.util.List<String> lines,
            String owner,
            boolean adminShop,
            Action action,
            Material held,
            boolean sneaking,
            boolean inVehicle,
            boolean creative,
            TradeFlights.ShopKey shop) {}

    private final AccountService accounts;
    private final EconomyService economy;
    private final TransactionService transactions;
    private final ShopVariantsService variants;
    private final MenuManager menus;
    private final ProtectionService protection;
    private final ShopBlockService shopBlocks;
    private final SignService signs;
    private final ChestShopConfiguration config;
    private final Message message;
    private final TradeFlights flights;

    private final ShopAccessCheck accessChecks;

    /**
     * Per-player timestamp of the last click handled (ADT-44). Main thread only, so a plain
     * {@link WeakHashMap} is safe; weak keys let logged-out players' entries be collected.
     */
    private final Map<Player, Long> lastClick = new WeakHashMap<>();

    @Inject
    public ShopClickServiceImpl(
            AccountService accounts,
            EconomyService economy,
            TransactionService transactions,
            ShopVariantsService variants,
            MenuManager menus,
            ProtectionService protection,
            ShopBlockService shopBlocks,
            SignService signs,
            ChestShopConfiguration config,
            Message message,
            TradeScheduler scheduler,
            ShopAccessCheck accessChecks) {
        this.accessChecks = accessChecks;
        this.accounts = accounts;
        this.economy = economy;
        this.transactions = transactions;
        this.variants = variants;
        this.menus = menus;
        this.protection = protection;
        this.shopBlocks = shopBlocks;
        this.signs = signs;
        this.config = config;
        this.message = message;
        this.flights = new TradeFlights(scheduler);
    }

    @Override
    public boolean admit(Player player) {
        // Throttle per player BEFORE any lookup: an auto-clicker would otherwise force a database
        // round-trip (and a worker) every tick. The old SpamClickProtector only cancelled the
        // already-built PendingTransaction, i.e. after the cost was already paid (ADT-44).
        long now = System.currentTimeMillis();
        Long last = lastClick.get(player);
        if (last != null && (now - last) < config.getShopInteractionInterval()) {
            return false;
        }
        lastClick.put(player, now);
        return true;
    }

    @Override
    public void click(Player player, Block block, Sign sign, Action action) {
        if (!admit(player)) {
            return;
        }

        String[] lines = sign.getLines();
        Click click = new Click(
                player,
                block,
                java.util.List.of(lines),
                SignService.getOwner(lines),
                signs.isAdminShop(sign),
                action,
                player.getInventory().getItemInMainHand().getType(),
                player.isSneaking(),
                player.isInsideVehicle(),
                player.getGameMode() == GameMode.CREATIVE,
                TradeFlights.ShopKey.of(block.getLocation()));
        // A click beyond the player's queue is dropped silently, like a throttled one.
        var _ = flights.enqueue(player.getUniqueId(), click.shop(), () -> begin(click), () -> {});
    }

    /** The click has reached the head of its player's and its shop's queue: read the ledger. */
    private void begin(Click click) {
        java.util.UUID playerId = click.player().getUniqueId();
        flights.async(() -> {
            Verdict verdict;
            try {
                if (SignService.isAccountToken(click.owner())) {
                    var scope = accessChecks.read(playerId, java.util.Set.of(click.owner()), permissionsFor(click));
                    Verdict result = scope.call(() -> decide(click));
                    flights.main(() -> scope.run(() -> apply(click, result)));
                    return;
                }
                verdict = decide(click);
            } catch (Throwable failure) {
                log.warn(
                        "ChestShop could not read who owns a shop for {}",
                        click.player().getName(),
                        failure);
                verdict = Verdict.of(Kind.FAILED);
            }
            Verdict answer = verdict;
            flights.main(() -> apply(click, answer));
        });
    }

    /** A right-click with a sign in hand is the only click that can open the sign editor. */
    private static boolean offersSignEditor(Click click) {
        return click.action() == RIGHT_CLICK_BLOCK && click.held().name().contains("SIGN");
    }

    /**
     * The firm permissions a click's decision reads: stock access for every click, and the authority to
     * destroy the shop only for a click that can open the sign editor.
     */
    private static java.util.Set<io.paradaux.chestshop.services.BusinessAccountService.Action> permissionsFor(
            Click click) {
        var stock = io.paradaux.chestshop.services.BusinessAccountService.Action.STOCK;
        var destroy = io.paradaux.chestshop.services.BusinessAccountService.Action.DESTROY;
        return offersSignEditor(click) ? java.util.Set.of(stock, destroy) : java.util.Set.of(stock);
    }

    /**
     * On a worker: what the clicker's role makes of the click. The same decisions the click handler made
     * inline before PAR-590, in the same order, from the snapshot alone.
     */
    private Verdict decide(Click click) {
        Player player = click.player();
        boolean right = click.action() == RIGHT_CLICK_BLOCK;
        boolean owner = accounts.isOwnerName(player, click.owner());
        boolean access = accounts.canAccessName(player, click.owner());
        boolean staff = owner || (config.isIgnoreAccessPerms() && access);
        String held = click.held().name();
        if (staff
                && offersSignEditor(click)
                && accounts.canUseName(
                        player, io.paradaux.chestshop.utils.Permissions.OTHER_NAME_DESTROY, click.owner())) {
            return Verdict.of(Kind.EDIT_SIGN);
        }
        if (staff && (held.endsWith("DYE") || held.endsWith("INK_SAC")) && right && config.isSignDying()) {
            return Verdict.of(Kind.DYE);
        }
        if (staff && !click.adminShop()) {
            if (access) {
                if (config.isAllowSignChestOpen() && !(config.isIgnoreCreativeMode() && click.creative())) {
                    if (click.sneaking()
                            || click.inVehicle()
                            || (config.isAllowLeftClickDestroying() && click.action() == LEFT_CLICK_BLOCK)) {
                        return Verdict.of(Kind.NOTHING);
                    }
                    return Verdict.of(Kind.CHEST);
                }
                // Owners and people with access may not buy/sell at their own shop. A shop whose firm
                // wallet was archived says so instead (PAR-584): once unlinked, its access rules no
                // longer describe why it can't trade.
                Account account = accounts.resolveAccount(click.owner());
                boolean closed = account != null && economy.isClosedBusinessAccount(account.getUuid());
                return new Verdict(Kind.DENIED, account, closed);
            }
        }
        return new Verdict(Kind.TRADE, accounts.resolveAccount(click.owner()), false);
    }

    /** Back on the main thread: carry out the verdict if the world is still as the click found it. */
    private void apply(Click click, Verdict verdict) {
        try {
            Player player = click.player();
            if (!player.isOnline()) {
                return;
            }
            if (verdict.kind() == Kind.FAILED) {
                message.send(player, "chestshop.TRADE_FAILED");
                return;
            }
            Block block = click.block();
            if (!(block.getState() instanceof Sign sign)
                    || !java.util.List.of(sign.getLines()).equals(click.lines())
                    || !player.getWorld().equals(block.getWorld())
                    || player.getLocation().distanceSquared(block.getLocation()) > REACH_SQUARED) {
                return;
            }
            switch (verdict.kind()) {
                case EDIT_SIGN -> editSign(click, sign);
                case DYE -> dye(click, sign);
                case CHEST -> showChestGUI(player, block, sign);
                case DENIED ->
                    message.send(
                            player,
                            verdict.closed() ? "chestshop.SHOP_ACCOUNT_CLOSED" : "chestshop.TRADE_DENIED_ACCESS_PERMS");
                case TRADE -> trade(click, sign, verdict.owner());
                default -> {
                    // NOTHING: the click is left alone.
                }
            }
        } catch (Throwable failure) {
            log.error("ChestShop could not finish a shop click", failure);
        } finally {
            flights.end(click.player().getUniqueId(), click.shop());
        }
    }

    /** The sign item is still in hand: reopen the editor on the face the player is looking at. */
    private void editSign(Click click, Sign sign) {
        Player player = click.player();
        if (stillHolding(click) && !sign.isWaxed()) {
            player.openSign(sign, sign.getInteractableSideFor(player));
        }
    }

    /** Apply a dye or ink as vanilla would: only if it changes the face, consuming one unless creative. */
    private void dye(Click click, Sign sign) {
        Player player = click.player();
        if (!stillHolding(click) || sign.isWaxed()) {
            return;
        }
        SignSide face = sign.getSide(sign.getInteractableSideFor(player));
        String held = click.held().name();
        Sound sound;
        if (held.equals("GLOW_INK_SAC")) {
            if (face.isGlowingText()) return;
            face.setGlowingText(true);
            sound = Sound.ITEM_GLOW_INK_SAC_USE;
        } else if (held.equals("INK_SAC")) {
            if (!face.isGlowingText()) return;
            face.setGlowingText(false);
            sound = Sound.ITEM_INK_SAC_USE;
        } else {
            DyeColor colour = DyeColor.valueOf(held.substring(0, held.length() - "_DYE".length()));
            if (face.getColor() == colour) return;
            face.setColor(colour);
            sound = Sound.ITEM_DYE_USE;
        }
        sign.update();
        if (!click.creative()) {
            ItemStack stack = player.getInventory().getItemInMainHand();
            stack.setAmount(stack.getAmount() - 1);
            player.getInventory().setItemInMainHand(stack.getAmount() > 0 ? stack : null);
        }
        sign.getWorld().playSound(sign.getLocation(), sound, SoundCategory.BLOCKS, 1f, 1f);
    }

    private boolean stillHolding(Click click) {
        return click.player().getInventory().getItemInMainHand().getType() == click.held();
    }

    private void showChestGUI(Player player, Block signBlock, Sign sign) {
        Container container = shopBlocks.findConnectedContainer(sign);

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

    /** A customer's click: the protection plugins, then a variants menu or the staged trade. */
    private void trade(Click click, Sign sign, Account owner) {
        Player player = click.player();
        if (config.isCheckAccessForShopUse() && !protection.canAccess(click.block(), player, true)) {
            message.send(player, "chestshop.TRADE_DENIED");
            return;
        }
        if (WildcardItems.isPattern(SignService.getItem(sign))) {
            var selection = variants.choices(sign, player, click.action());
            if (selection != null) menus.open(player, ShopVariantsMenu.class, selection);
            return;
        }
        PendingTransaction pending = transactions.prepare(owner, sign, player, click.action(), null, null);
        if (pending == null) return;

        // Validates, moves the goods and settles the money in stages, keeping the database off this
        // (main) thread; any rejection is messaged from there. The trade is queued before this click
        // leaves its own queue, so trades are queued in click order.
        var _ = transactions.submit(pending);
    }
}
