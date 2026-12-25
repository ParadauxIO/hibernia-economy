package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.model.Transaction.TransactionType.BUY;
import static io.paradaux.chestshop.model.Transaction.TransactionType.SELL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.PendingTransaction.TransactionOutcome;
import io.paradaux.chestshop.model.Transaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.AdminBypassService;
import io.paradaux.chestshop.services.InventoryService;
import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.PartialFillCalculator;
import io.paradaux.chestshop.services.RestrictedSignService;
import io.paradaux.chestshop.services.SignBreakService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.TradeValidator;
import io.paradaux.hibernia.framework.i18n.Message;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.stubbing.Answer;

/**
 * Coverage for {@link TradeValidator}: the ordered pre-trade validation steps, cancellation
 * outcomes, error messaging (client + owner, with cooldowns), free-shop flagging/removal and
 * notification-cooldown clearing. The economy is a {@link FakeEconomy} hand-double (its {@code bind}
 * signature references Treasury types absent from the test runtime); every other collaborator is a
 * Mockito mock. Split out of the former TransactionServiceImplTest (chestshop/structure/0001).
 */
class TradeValidatorTest {

    private FakeEconomy economy;
    private AccountService accounts;
    private SignBreakService signBreak;
    private Message message;
    private ItemService items;
    private ChestShopConfiguration config;
    private SignService signService;
    private InventoryService inventoryService;
    private AdminBypassService adminBypass;
    private RestrictedSignService restrictedSign;
    private PartialFillCalculator partialFill;
    private io.paradaux.chestshop.services.ShopBlockService shopBlocks;

    /** Test-driven wall clock for the notification cooldown (deterministic — no Thread.sleep). */
    private final long[] clockNow = {1_000_000L};

    private TradeValidator validator;

    @BeforeEach
    void setUp() {
        economy = new FakeEconomy();
        accounts = mock(AccountService.class);
        signBreak = mock(SignBreakService.class);
        message = mock(Message.class);
        items = mock(ItemService.class);
        config = mock(ChestShopConfiguration.class);
        signService = mock(SignService.class);
        inventoryService = mock(InventoryService.class);
        adminBypass = mock(AdminBypassService.class);
        restrictedSign = mock(RestrictedSignService.class);
        partialFill = mock(PartialFillCalculator.class);
        shopBlocks = mock(io.paradaux.chestshop.services.ShopBlockService.class);

        lenient().when(config.getValidPlayernameRegexp()).thenReturn("^[A-Za-z0-9_]{1,16}$");
        lenient().when(config.getNotificationMessageCooldown()).thenReturn(0L);
        lenient().when(config.getMaxShopAmount()).thenReturn(3840);
        lenient().when(items.getItemList(any())).thenReturn("64 Stone");
        lenient().when(items.getName(any())).thenReturn("Stone");
        lenient()
                .when(message.component(anyString(), any(java.util.Map.class)))
                .thenReturn(net.kyori.adventure.text.Component.empty());
        lenient()
                .when(message.component(anyString(), any(Object[].class)))
                .thenReturn(net.kyori.adventure.text.Component.empty());

        validator = new TradeValidatorImpl(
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
                () -> clockNow[0]);
    }

    // ── builders ──────────────────────────────────────────────────────────────

    private ItemStack item(Material type, int amount) {
        int[] amt = {amount};
        Answer<Object> behaviour = inv -> switch (inv.getMethod().getName()) {
            case "getType" -> type;
            case "getAmount" -> amt[0];
            case "setAmount" -> {
                amt[0] = inv.getArgument(0);
                yield null;
            }
            case "clone" -> item(type, amt[0]);
            case "toString" -> "Item(" + type + "x" + amt[0] + ")";
            case "equals" -> inv.getMock() == inv.getArgument(0);
            case "hashCode" -> System.identityHashCode(inv.getMock());
            default -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(inv);
        };
        return mock(ItemStack.class, behaviour);
    }

    private Player player(String name, UUID id) {
        Player p = mock(Player.class);
        lenient().when(p.getName()).thenReturn(name);
        lenient().when(p.getUniqueId()).thenReturn(id);
        lenient().when(p.getGameMode()).thenReturn(GameMode.SURVIVAL);
        lenient().when(p.getInventory()).thenReturn(mock(PlayerInventory.class));
        return p;
    }

    private Location location(World world) {
        Location loc = mock(Location.class);
        lenient().when(loc.getWorld()).thenReturn(world);
        lenient().when(loc.getBlockX()).thenReturn(1);
        lenient().when(loc.getBlockY()).thenReturn(64);
        lenient().when(loc.getBlockZ()).thenReturn(2);
        return loc;
    }

    private Sign sign(Location loc) {
        World w = loc.getWorld();
        Sign s = mock(Sign.class);
        lenient().when(s.getLocation()).thenReturn(loc);
        lenient().when(s.getWorld()).thenReturn(w);
        lenient().when(s.getLines()).thenReturn(new String[] {"Alice", "1", "B 5", "STONE"});
        return s;
    }

    private PendingTransaction pending(
            Transaction.TransactionType type,
            boolean unlimited,
            Sign s,
            Player client,
            Account owner,
            Inventory ownerInv,
            ItemStack[] stock,
            BigDecimal price) {
        return new PendingTransaction(ownerInv, mock(Inventory.class), stock, price, client, owner, s, type, unlimited);
    }

    private Account owner() {
        return new Account("Alice", "Alice", UUID.randomUUID());
    }

    // ═══════════════════════════ clearNotificationCooldowns ═══════════════════════════

    @Test
    void clearNotificationCooldowns_letsTheNextOwnerNotificationThroughImmediately() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(false);
            when(config.getNotificationMessageCooldown()).thenReturn(60L); // 60s window
            when(config.isShowMessageFullShop()).thenReturn(true); // SHOW_MESSAGE_FULL_SHOP default
            Player client = player("Notch", UUID.randomUUID());
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());

            validateStaged(pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5")));
            validator.clearNotificationCooldowns(ownerId); // e.g. the owner rejoined
            validateStaged(pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5")));

            // Without the clear, the second notification would be swallowed by the 60s cooldown.
            verify(ownerPlayer, org.mockito.Mockito.times(2))
                    .sendMessage(any(net.kyori.adventure.text.Component.class));
        }
    }

    /**
     * The validation as the staged trade runs it: the world checks, the ledger checks if the trade is
     * still valid, then the rejection message.
     */
    private void validateStaged(PendingTransaction ctx) {
        validator.validateWorld(ctx, true);
        if (!ctx.isCancelled()) {
            validator.validateEconomy(ctx);
        }
        validator.reject(ctx);
    }

    // ═══════════════════════════ validate — individual validators ═══════════════════════════

    @Test
    void validate_rejectsAdminShopClientName() {
        Player client = player("Server", UUID.randomUUID());
        when(signService.isAdminShop("Server")).thenReturn(true);
        PendingTransaction ctx = pending(
                BUY,
                false,
                sign(location(mock(World.class))),
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                new BigDecimal("5"));
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_CLIENT_NAME);
    }

    @Test
    void validate_rejectsInvalidClientNameByRegex() {
        Player client = player("bad name!", UUID.randomUUID());
        when(signService.isAdminShop("bad name!")).thenReturn(false);
        PendingTransaction ctx = pending(
                BUY,
                false,
                sign(location(mock(World.class))),
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                new BigDecimal("5"));
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_CLIENT_NAME);
    }

    @Test
    void validate_rejectsCreativeMode() {
        Player client = player("Notch", UUID.randomUUID());
        when(client.getGameMode()).thenReturn(GameMode.CREATIVE);
        when(config.isIgnoreCreativeMode()).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getPrice(any(Sign.class))).thenReturn("b5");
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    sign(location(mock(World.class))),
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CREATIVE_MODE_PROTECTION);
        }
    }

    @Test
    void validate_flagsAndRemovesFreeShop() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(false);
        Block block = mock(Block.class);
        Sign s = sign(location(mock(World.class)));
        when(s.getBlock()).thenReturn(block);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getPrice(s)).thenReturn("b0"); // free buy price
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    s,
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
            assertThat(ctx.isRejectedAsFreeShop()).isTrue();
            verify(signBreak).sendShopDestroyed(s, client);
            verify(block).breakNaturally();
        }
    }

    @Test
    void validate_freeShopSkipped_whenAllowFreeShopsOn() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(true);
        when(config.isAllowPartialTransactions()).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            when(adminBypass.has(any(), any())).thenReturn(true);
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
            PendingTransaction ctx = pending(
                    BUY,
                    true,
                    sign(location(mock(World.class))),
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validate_freeShop_skippedWhenSignNull() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(false);
        when(config.isAllowPartialTransactions()).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem((Sign) null)).thenReturn("STONE");
            when(adminBypass.has(any(), any())).thenReturn(true);
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
            // sign null → flagFreeShop returns early; unlimited owner so invalid-shop passes
            PendingTransaction ctx = pending(
                    BUY,
                    true,
                    null,
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validate_rejectsMissingPrice_forBuy() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(true);
        PendingTransaction ctx = pending(
                BUY,
                false,
                sign(location(mock(World.class))),
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                io.paradaux.chestshop.utils.PriceUtil.NO_PRICE);
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_SELL_THIS_ITEM);
    }

    @Test
    void validate_rejectsMissingPrice_forSell() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(true);
        PendingTransaction ctx = pending(
                SELL,
                false,
                sign(location(mock(World.class))),
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                io.paradaux.chestshop.utils.PriceUtil.NO_PRICE);
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_BUY_THIS_ITEM);
    }

    @Test
    void validate_rejectsEmptyStock() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(true);
        PendingTransaction ctx = pending(
                BUY,
                false,
                sign(location(mock(World.class))),
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {null},
                new BigDecimal("5"));
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
    }

    @Test
    void validate_rejectsNonAdminShopWithoutContainer() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(true);
        Sign s = sign(location(mock(World.class)));
        when(signService.isAdminShop(s)).thenReturn(false);
        PendingTransaction ctx = pending(
                BUY, false, s, client, owner(), null, new ItemStack[] {item(Material.STONE, 1)}, new BigDecimal("5"));
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
    }

    // ── playernamePattern caching (regex change) ──
    @Test
    void validate_recompilesRegex_whenConfigChanges() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(true);
        when(config.isAllowPartialTransactions()).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            when(adminBypass.has(any(), any())).thenReturn(true);
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
            PendingTransaction ctx1 = pending(
                    BUY,
                    true,
                    sign(location(mock(World.class))),
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx1);
            // change the configured regex → pattern must be recompiled on the next validate
            when(config.getValidPlayernameRegexp()).thenReturn("^[A-Za-z]{1,16}$");
            PendingTransaction ctx2 = pending(
                    BUY,
                    true,
                    sign(location(mock(World.class))),
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx2);
            assertThat(ctx2.isCancelled()).isFalse();
        }
    }

    // ═══════════════════════════ checkFundsAndStock (partial disabled) ═══════════════════════════

    @Test
    void validate_buy_insufficientFunds() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> false;
        when(inventoryService.hasItems(any(), any())).thenReturn(true); // the stock passes; the ledger check fails
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY);
    }

    @Test
    void validate_buy_outOfStock() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(false);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST);
    }

    @Test
    void validate_sell_shopOutOfMoney() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> false;
        when(inventoryService.hasItems(any(), any())).thenReturn(true); // the stock passes; the ledger check fails
        PendingTransaction ctx = wholeTradeCtx(SELL, client);
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_HAVE_ENOUGH_MONEY);
    }

    @Test
    void validate_sell_clientLacksItems() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(false);
        PendingTransaction ctx = wholeTradeCtx(SELL, client);
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_STOCK_IN_INVENTORY);
    }

    @Test
    void validate_buy_passesAllChecks() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(true);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validateStaged(ctx);
        assertThat(ctx.isCancelled()).isFalse();
    }

    private void setupWholeTradeConfig() {
        when(config.isAllowFreeShops()).thenReturn(true);
        when(config.isAllowPartialTransactions()).thenReturn(false);
        lenient().when(adminBypass.has(any(), any())).thenReturn(true);
        lenient().when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        lenient()
                .when(accounts.isIgnoring(any(UUID.class)))
                .thenReturn(true); // suppress owner notifications by default
    }

    private PendingTransaction wholeTradeCtx(Transaction.TransactionType type, Player client) {
        Sign s = sign(location(mock(World.class)));
        lenient().when(signService.isAdminShop(s)).thenReturn(false);
        return pending(
                type,
                false,
                s,
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                new BigDecimal("5"));
    }

    // ═══════════════════════════ checkPermissions ═══════════════════════════

    @Test
    void validate_buy_permissionDeniedByHashNode() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class);
                MockedStatic<io.paradaux.chestshop.utils.Permissions> perms =
                        mockStatic(io.paradaux.chestshop.utils.Permissions.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("#42");
            perms.when(() -> io.paradaux.chestshop.utils.Permissions.hasPermissionSetFalse(eq(client), any()))
                    .thenReturn(true);
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
        }
    }

    @Test
    void validate_buy_permissionDeniedPerMaterial() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(false); // no buy permission at all
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
        }
    }

    @Test
    void validate_sell_permissionGrantedPerMaterialNode() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        // deny the base SELL node but grant the per-material node → second half of the || fires.
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.SELL)))
                .thenReturn(false);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.SELL_ID + "stone")))
                .thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            PendingTransaction ctx = wholeTradeCtx(SELL, client);
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    // ═══════════════════════════ checkStockFits ═══════════════════════════

    @Test
    void validate_sell_noSpaceInChest() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(false); // chest full
            PendingTransaction ctx = wholeTradeCtx(SELL, client);
            when(accounts.isIgnoring(any(UUID.class))).thenReturn(true); // suppress owner notify
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
        }
    }

    @Test
    void validate_buy_noSpaceInInventory() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(false);
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_SPACE_IN_INVENTORY);
        }
    }

    @Test
    void validate_sell_unlimitedOwner_skipsChestSpaceCheck() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            Sign s = sign(location(mock(World.class)));
            when(signService.isAdminShop(s)).thenReturn(true); // unlimited owner ⇒ admin shop
            PendingTransaction ctx = pending(
                    SELL,
                    true,
                    s,
                    client,
                    owner(),
                    null,
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    // ═══════════════════════════ sendErrorMessage (outcome injected via partialFill) ═══════════════════════════

    /** Reach {@code sendErrorMessage} with the given outcome by having partialFill cancel the ctx. */
    private PendingTransaction injectOutcome(
            TransactionOutcome outcome, Player client, Account owner, Inventory ownerInv) {
        when(config.isAllowFreeShops()).thenReturn(true);
        when(config.isAllowPartialTransactions()).thenReturn(true);
        doAnswer(inv -> {
                    ((PendingTransaction) inv.getArgument(0)).setCancelled(outcome);
                    return null;
                })
                .when(partialFill)
                .adjustBuyWorld(any());
        Sign s = sign(location(mock(World.class)));
        return pending(
                BUY, false, s, client, owner, ownerInv, new ItemStack[] {item(Material.STONE, 1)}, new BigDecimal("5"));
    }

    @Test
    void sendError_clientDepositFailed() {
        Player client = player("Notch", UUID.randomUUID());
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.CLIENT_DEPOSIT_FAILED, client, owner(), mock(Inventory.class));
        validateStaged(ctx);
        verify(message).send(client, "chestshop.CLIENT_DEPOSIT_FAILED");
    }

    @Test
    void sendError_shopIsRestricted() {
        Player client = player("Notch", UUID.randomUUID());
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.SHOP_IS_RESTRICTED, client, owner(), mock(Inventory.class));
        validateStaged(ctx);
        verify(message).send(client, "chestshop.ACCESS_DENIED");
    }

    @Test
    void sendError_defaultOutcome_sendsNothing() {
        Player client = player("Notch", UUID.randomUUID());
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.SPAM_CLICKING_PROTECTION, client, owner(), mock(Inventory.class));
        validateStaged(ctx);
        verify(message, never()).send(any(org.bukkit.command.CommandSender.class), anyString());
    }

    @Test
    void sendError_shopDepositFailed_notifiesOwnerToo() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            Player client = player("Notch", UUID.randomUUID());
            PendingTransaction ctx =
                    injectOutcome(TransactionOutcome.SHOP_DEPOSIT_FAILED, client, owner, mock(Inventory.class));
            validateStaged(ctx);
            verify(message).send(client, "chestshop.SHOP_DEPOSIT_FAILED");
            verify(ownerPlayer).sendMessage(any(net.kyori.adventure.text.Component.class));
        }
    }

    // ═══════════════════════════ sendShopLocationMessage / sendMessageToOwner ═══════════════════════════

    @Test
    void sendError_notEnoughSpaceInChest_notifiesOnlineOwner_worldNamed() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(false); // owner wants the message
            when(config.isShowMessageFullShop()).thenReturn(true); // SHOW_MESSAGE_FULL_SHOP default
            Player client = player("Notch", UUID.randomUUID());
            Sign s = sign(location(world));
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    s,
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));

            validateStaged(ctx);

            verify(ownerPlayer).sendMessage(any(net.kyori.adventure.text.Component.class));
            verify(message).send(client, "chestshop.NOT_ENOUGH_SPACE_IN_CHEST");
        }
    }

    @Test
    void sendError_notEnoughStockInChest_ownerOffline_worldNull() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId))
                    .thenReturn(null); // owner offline → sendMessageToOwner returns early
            when(accounts.isIgnoring(ownerId)).thenReturn(false);
            when(config.isShowMessageOutOfStock()).thenReturn(true); // SHOW_MESSAGE_OUT_OF_STOCK default
            Player client = player("Notch", UUID.randomUUID());
            Sign s = sign(location(null)); // world unloaded → "?" placeholder
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    s,
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));

            validateStaged(ctx);

            verify(message).send(client, "chestshop.NOT_ENOUGH_STOCK");
        }
    }

    @Test
    void sendError_ownerNotification_respectsCooldown() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(false);
            when(config.isShowMessageFullShop()).thenReturn(true); // SHOW_MESSAGE_FULL_SHOP default
            when(config.getNotificationMessageCooldown()).thenReturn(60L); // 60s window
            Player client = player("Notch", UUID.randomUUID());
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());

            PendingTransaction ctx1 = pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx1);
            PendingTransaction ctx2 = pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx2);

            // First notify sent; the second is swallowed by the cooldown.
            verify(ownerPlayer, org.mockito.Mockito.times(1))
                    .sendMessage(any(net.kyori.adventure.text.Component.class));
        }
    }

    @Test
    void sendError_notEnoughSpaceInChest_suppressedWhenOwnerIgnoresAndConfigOff() {
        Player client = player("Notch", UUID.randomUUID());
        Account owner = owner();
        when(accounts.isIgnoring(owner.getUuid())).thenReturn(true);
        when(config.isShowMessageFullShop()).thenReturn(false);
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST, client, owner, mock(Inventory.class));
        validateStaged(ctx);
        verify(message).send(client, "chestshop.NOT_ENOUGH_SPACE_IN_CHEST");
    }

    @Test
    void sendError_notEnoughStockInChest_suppressedWhenOwnerIgnoresAndConfigOff() {
        Player client = player("Notch", UUID.randomUUID());
        Account owner = owner();
        when(accounts.isIgnoring(owner.getUuid())).thenReturn(true);
        when(config.isShowMessageOutOfStock()).thenReturn(false);
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST, client, owner, mock(Inventory.class));
        validateStaged(ctx);
        verify(message).send(client, "chestshop.NOT_ENOUGH_STOCK");
    }

    // ═══════════════════════════ remaining branch fills ═══════════════════════════

    @Test
    void validate_preCancelledCtx_shortCircuitsEveryValidator() {
        Player client = player("Notch", UUID.randomUUID());
        PendingTransaction ctx = pending(
                BUY,
                false,
                sign(location(mock(World.class))),
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                new BigDecimal("5"));
        ctx.setCancelled(TransactionOutcome.OTHER); // already cancelled ⇒ each validator returns early
        validateStaged(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.OTHER);
    }

    @Test
    void validate_freeShopCheck_pricesNotFree_passesThrough() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(false);
        when(config.isAllowPartialTransactions()).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getPrice(any(Sign.class))).thenReturn("b5:s3"); // not free
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            when(adminBypass.has(any(), any())).thenReturn(true);
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
            PendingTransaction ctx = pending(
                    BUY,
                    true,
                    sign(location(mock(World.class))),
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validate_buy_unlimitedOwner_skipsWholeStockCheck() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(adminBypass.has(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            Sign s = sign(location(mock(World.class)));
            when(signService.isAdminShop(s)).thenReturn(true);
            PendingTransaction ctx = pending(
                    BUY,
                    true,
                    s,
                    client,
                    owner(),
                    null,
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validate_buy_permissionGrantedPerMaterialNode() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.BUY)))
                .thenReturn(false);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.BUY_ID + "stone")))
                .thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validate_hashItemLine_notSetFalse_proceedsToLoop() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class)))
                    .thenReturn("#7"); // '#' present but no set-false override
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void sendError_notEnoughSpaceInChest_notifiesWhenConfigFlagOn() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(true); // ignoring, but the config flag forces the message
            when(config.isShowMessageFullShop()).thenReturn(true);
            when(config.isCstoggleTogglesFullShop()).thenReturn(false);
            Player client = player("Notch", UUID.randomUUID());
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            verify(ownerPlayer).sendMessage(any(net.kyori.adventure.text.Component.class));
        }
    }

    @Test
    void sendError_notEnoughSpaceInChest_silentWhenConfigFlagOffEvenIfOwnerNotIgnoring() {
        // Regression: `show && !toggles || !ignoring` parsed as `(show && !toggles) || !ignoring`,
        // so SHOW_MESSAGE_FULL_SHOP=false still notified every owner who hadn't /cstoggle'd.
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(false);
            when(config.isShowMessageFullShop()).thenReturn(false);
            Player client = player("Notch", UUID.randomUUID());
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            verify(ownerPlayer, org.mockito.Mockito.never()).sendMessage(any(net.kyori.adventure.text.Component.class));
            verify(message).send(client, "chestshop.NOT_ENOUGH_SPACE_IN_CHEST");
        }
    }

    @Test
    void sendError_notEnoughStockInChest_notifiesWhenConfigFlagOn() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(true);
            when(config.isShowMessageOutOfStock()).thenReturn(true);
            when(config.isCstoggleTogglesOutOfStock()).thenReturn(false);
            Player client = player("Notch", UUID.randomUUID());
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            verify(ownerPlayer).sendMessage(any(net.kyori.adventure.text.Component.class));
        }
    }

    @Test
    void validate_creativeIgnoredButPlayerSurvival_passes() {
        Player client = player("Notch", UUID.randomUUID());
        when(client.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(config.isIgnoreCreativeMode()).thenReturn(true); // enabled, but the player isn't creative
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        when(adminBypass.has(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validate_sellFreeShop_isFlagged() {
        Player client = player("Notch", UUID.randomUUID());
        when(config.isAllowFreeShops()).thenReturn(false);
        Sign s = sign(location(mock(World.class)));
        when(s.getBlock()).thenReturn(mock(Block.class));
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getPrice(s)).thenReturn("b5:s0"); // buy 5 (not free), sell 0 (free)
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    s,
                    client,
                    owner(),
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            validateStaged(ctx);
            assertThat(ctx.isRejectedAsFreeShop()).isTrue();
        }
    }

    @Test
    void validate_buy_permissionDeniedWhenBasePermissionSetFalse() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.BUY)))
                .thenReturn(true);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.BUY_ID + "stone")))
                .thenReturn(false);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class);
                MockedStatic<io.paradaux.chestshop.utils.Permissions> perms =
                        mockStatic(io.paradaux.chestshop.utils.Permissions.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            // base BUY held, but the per-material node is explicitly set-false → the &&-clause fails,
            // and the per-material grant is also absent → denied.
            perms.when(() -> io.paradaux.chestshop.utils.Permissions.hasPermissionSetFalse(
                            eq(client), eq(io.paradaux.chestshop.utils.Permissions.BUY_ID + "stone")))
                    .thenReturn(true);
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
        }
    }

    @Test
    void validate_sell_permissionDeniedByHashNode() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class);
                MockedStatic<io.paradaux.chestshop.utils.Permissions> perms =
                        mockStatic(io.paradaux.chestshop.utils.Permissions.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("#9");
            perms.when(() -> io.paradaux.chestshop.utils.Permissions.hasPermissionSetFalse(eq(client), any()))
                    .thenReturn(true); // SELL_ID + "#9" set-false → denied
            PendingTransaction ctx = wholeTradeCtx(SELL, client);
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
        }
    }

    @Test
    void validate_sell_permissionDeniedWhenBaseSetFalseAndNoMaterialNode() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> true;
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.SELL)))
                .thenReturn(true);
        when(adminBypass.has(eq(client), eq(io.paradaux.chestshop.utils.Permissions.SELL_ID + "stone")))
                .thenReturn(false);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class);
                MockedStatic<io.paradaux.chestshop.utils.Permissions> perms =
                        mockStatic(io.paradaux.chestshop.utils.Permissions.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");
            perms.when(() -> io.paradaux.chestshop.utils.Permissions.hasPermissionSetFalse(
                            eq(client), eq(io.paradaux.chestshop.utils.Permissions.SELL_ID + "stone")))
                    .thenReturn(true);
            PendingTransaction ctx = wholeTradeCtx(SELL, client);
            validateStaged(ctx);
            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
        }
    }

    @Test
    void sendError_ownerNotification_resendsAfterCooldownExpires() {
        try (MockedStatic<Bukkit> bk = mockStatic(Bukkit.class)) {
            World world = mock(World.class);
            when(world.getName()).thenReturn("world");
            UUID ownerId = UUID.randomUUID();
            Account owner = new Account("Alice", "Alice", ownerId);
            Player ownerPlayer = player("Alice", ownerId);
            bk.when(() -> Bukkit.getPlayer(ownerId)).thenReturn(ownerPlayer);
            when(accounts.isIgnoring(ownerId)).thenReturn(false);
            when(config.isShowMessageFullShop()).thenReturn(true); // SHOW_MESSAGE_FULL_SHOP default
            when(config.getNotificationMessageCooldown()).thenReturn(1L); // 1-second window
            Player client = player("Notch", UUID.randomUUID());
            when(config.isAllowFreeShops()).thenReturn(true);
            when(config.isAllowPartialTransactions()).thenReturn(true);
            doAnswer(inv -> {
                        ((PendingTransaction) inv.getArgument(0))
                                .setCancelled(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);
                        return null;
                    })
                    .when(partialFill)
                    .adjustBuyWorld(any());

            validateStaged(pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5")));
            clockNow[0] += 1100L; // advance past the 1-second cooldown window (deterministic; no sleep)
            validateStaged(pending(
                    BUY,
                    false,
                    sign(location(world)),
                    client,
                    owner,
                    mock(Inventory.class),
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5")));

            // Cooldown expired between the two → both notifications delivered.
            verify(ownerPlayer, org.mockito.Mockito.times(2))
                    .sendMessage(any(net.kyori.adventure.text.Component.class));
        }
    }

    @Test
    void sendError_fullShop_suppressedWhenCstoggleTogglesAndIgnoring() {
        Player client = player("Notch", UUID.randomUUID());
        Account owner = owner();
        when(accounts.isIgnoring(owner.getUuid())).thenReturn(true);
        when(config.isShowMessageFullShop()).thenReturn(true);
        when(config.isCstoggleTogglesFullShop()).thenReturn(true); // cstoggle on → the config term is false
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST, client, owner, mock(Inventory.class));
        validateStaged(ctx);
        verify(message).send(client, "chestshop.NOT_ENOUGH_SPACE_IN_CHEST");
    }

    @Test
    void sendError_outOfStock_suppressedWhenCstoggleTogglesAndIgnoring() {
        Player client = player("Notch", UUID.randomUUID());
        Account owner = owner();
        when(accounts.isIgnoring(owner.getUuid())).thenReturn(true);
        when(config.isShowMessageOutOfStock()).thenReturn(true);
        when(config.isCstoggleTogglesOutOfStock()).thenReturn(true);
        PendingTransaction ctx =
                injectOutcome(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST, client, owner, mock(Inventory.class));
        validateStaged(ctx);
        verify(message).send(client, "chestshop.NOT_ENOUGH_STOCK");
    }

    @Test
    void removeFlaggedFreeShop_guardsAgainstNullSign() {
        // Defensive guard: a free-shop rejection flag with no sign is a no-op (the destructive
        // removal needs a block to break). rejectedAsFreeShop is set via its public setter here;
        // an invalid client name cancels early so removeFlaggedFreeShop is the only step that runs.
        Player client = player("bad name!", UUID.randomUUID());
        when(signService.isAdminShop("bad name!")).thenReturn(false);
        PendingTransaction ctx = pending(
                BUY,
                false,
                null,
                client,
                owner(),
                mock(Inventory.class),
                new ItemStack[] {item(Material.STONE, 1)},
                new BigDecimal("5"));
        ctx.setRejectedAsFreeShop(true);

        validateStaged(ctx);

        verify(signBreak, never()).sendShopDestroyed(any(), any());
    }

    // ═══════════════════════════ the world / ledger split (PAR-590) ═══════════════════════════

    @Test
    void validateEconomy_buy_insufficientFunds() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> false;
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateEconomy(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_ENOUGH_MONEY);
    }

    @Test
    void validateEconomy_sell_shopOutOfMoney() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> false;
        PendingTransaction ctx = wholeTradeCtx(SELL, client);
        validator.validateEconomy(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_HAVE_ENOUGH_MONEY);
    }

    @Test
    void validateEconomy_neverLooksAtInventoriesOrPermissions() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateEconomy(ctx);
        assertThat(ctx.isCancelled()).isFalse();
        org.mockito.Mockito.verifyNoInteractions(inventoryService, adminBypass, restrictedSign);
    }

    @Test
    void validateEconomy_archivedFirmWallet_refusesTheTrade() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.closedBusinessAccount = true;
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateEconomy(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_ACCOUNT_CLOSED);
    }

    @Test
    void validateEconomy_ownerWithoutALedgerAccount_refusesTheTrade() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasAccount = false;
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateEconomy(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.NO_ECONOMY_ACCOUNT);
    }

    @Test
    void validateEconomy_adminShopNeedsNoLedgerAccount() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasAccount = false;
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        when(signService.isAdminShop(ctx.getSign())).thenReturn(true);
        validator.validateEconomy(ctx);
        assertThat(ctx.isCancelled()).isFalse();
    }

    @Test
    void validateEconomy_aLedgerThatThrowsRejectsTheTradeAsFailedInsteadOfEscaping() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> {
            throw new IllegalStateException("db down");
        };
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateEconomy(ctx);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.TRADE_FAILED);
    }

    @Test
    void validateEconomy_partialMode_runsOnlyTheLedgerHalvesOfThePartialFill() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        when(config.isAllowPartialTransactions()).thenReturn(true);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateEconomy(ctx);
        verify(partialFill).adjustBuyEconomy(ctx);
        verify(partialFill).adjustSellEconomy(ctx);
        verify(partialFill, never()).adjustBuyWorld(ctx);
        verify(partialFill, never()).adjustSellWorld(ctx);
    }

    @Test
    void validateWorld_neverReadsTheLedger() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        economy.hasFunds = (u, a) -> false; // would fail the money check if anything asked
        when(inventoryService.hasItems(any(), any())).thenReturn(true);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateWorld(ctx, true);
        assertThat(ctx.isCancelled()).isFalse();
        assertThat(economy.ledgerCalls).isZero();
    }

    @Test
    void validateWorld_outOfStockIsAWorldFailure() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        when(inventoryService.hasItems(any(), any())).thenReturn(false);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateWorld(ctx, true);
        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_STOCK_IN_CHEST);
    }

    @Test
    void validateWorld_doesNotMessageUntilTheCallerRejects() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        when(inventoryService.hasItems(any(), any())).thenReturn(false);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateWorld(ctx, true);
        org.mockito.Mockito.verifyNoInteractions(message);
        validator.reject(ctx);
        verify(message).send(client, "chestshop.NOT_ENOUGH_STOCK");
    }

    @Test
    void validateWorld_partialMode_runsOnlyTheWorldHalvesOfThePartialFill() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        when(config.isAllowPartialTransactions()).thenReturn(true);
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        validator.validateWorld(ctx, true);
        verify(partialFill).adjustBuyWorld(ctx);
        verify(partialFill).adjustSellWorld(ctx);
        verify(partialFill, never()).adjustBuyEconomy(ctx);
        verify(partialFill, never()).adjustSellEconomy(ctx);
    }

    // ── every world check runs in the world half, not only in the legacy one-shot validate ──────

    private PendingTransaction worldTrade(Transaction.TransactionType type, Player client) {
        setupWholeTradeConfig();
        lenient().when(inventoryService.hasItems(any(), any())).thenReturn(true);
        return wholeTradeCtx(type, client);
    }

    @Test
    void validateWorld_rejectsAnAdminShopNameAndAMalformedClientName() {
        Player admin = player("Server", UUID.randomUUID());
        when(signService.isAdminShop("Server")).thenReturn(true);
        PendingTransaction viaAdminName = worldTrade(BUY, admin);
        validator.validateWorld(viaAdminName, true);
        assertThat(viaAdminName.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_CLIENT_NAME);

        PendingTransaction viaRegex = worldTrade(BUY, player("bad name!", UUID.randomUUID()));
        validator.validateWorld(viaRegex, true);
        assertThat(viaRegex.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_CLIENT_NAME);
    }

    @Test
    void validateWorld_rejectsCreativeModeOnlyWhenConfigured() {
        Player client = player("Notch", UUID.randomUUID());
        when(client.getGameMode()).thenReturn(GameMode.CREATIVE);
        PendingTransaction allowed = worldTrade(BUY, client);
        validator.validateWorld(allowed, true);
        assertThat(allowed.getTransactionOutcome()).isNotEqualTo(TransactionOutcome.CREATIVE_MODE_PROTECTION);

        when(config.isIgnoreCreativeMode()).thenReturn(true);
        PendingTransaction blocked = worldTrade(BUY, client);
        validator.validateWorld(blocked, true);
        assertThat(blocked.getTransactionOutcome()).isEqualTo(TransactionOutcome.CREATIVE_MODE_PROTECTION);
    }

    @Test
    void validateWorld_flagsALegacyFreeShopForRemovalAfterRejection() {
        Player client = player("Notch", UUID.randomUUID());
        PendingTransaction ctx = worldTrade(BUY, client);
        when(config.isAllowFreeShops()).thenReturn(false);
        Block block = mock(Block.class);
        when(ctx.getSign().getBlock()).thenReturn(block);
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getPrice(ctx.getSign())).thenReturn("b0");

            validator.validateWorld(ctx, true);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
            assertThat(ctx.isRejectedAsFreeShop()).isTrue();
            verify(block, never()).breakNaturally(); // removal waits for the caller's reject()
            validator.reject(ctx);
            verify(block).breakNaturally();
        }
    }

    @Test
    void validateWorld_rejectsADirectionTheShopDoesNotOffer() {
        PendingTransaction buy = worldTrade(BUY, player("Notch", UUID.randomUUID()));
        buy.setExactPrice(io.paradaux.chestshop.utils.PriceUtil.NO_PRICE);
        validator.validateWorld(buy, true);
        assertThat(buy.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_SELL_THIS_ITEM);

        PendingTransaction sell = worldTrade(SELL, player("Notch", UUID.randomUUID()));
        sell.setExactPrice(io.paradaux.chestshop.utils.PriceUtil.NO_PRICE);
        validator.validateWorld(sell, true);
        assertThat(sell.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_DOES_NOT_BUY_THIS_ITEM);
    }

    @Test
    void validateWorld_rejectsAShopWithNoStockOrNoContainer() {
        PendingTransaction noStock = worldTrade(BUY, player("Notch", UUID.randomUUID()));
        noStock.setStock(new ItemStack[] {null});
        validator.validateWorld(noStock, true);
        assertThat(noStock.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);

        Sign s = sign(location(mock(World.class)));
        PendingTransaction noContainer = pending(
                BUY,
                false,
                s,
                player("Notch", UUID.randomUUID()),
                owner(),
                null,
                new ItemStack[] {item(Material.STONE, 1)},
                new BigDecimal("5"));
        validator.validateWorld(noContainer, true);
        assertThat(noContainer.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
    }

    @Test
    void validateWorld_checksPermissionsAndSpaceAndStockOfTheRightSide() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("STONE");

            PendingTransaction noPermission = worldTrade(BUY, player("Notch", UUID.randomUUID()));
            when(adminBypass.has(any(), any())).thenReturn(false);
            validator.validateWorld(noPermission, true);
            assertThat(noPermission.getTransactionOutcome())
                    .isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);

            when(adminBypass.has(any(), any())).thenReturn(true);
            PendingTransaction buyerFull = worldTrade(BUY, player("Notch", UUID.randomUUID()));
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(false);
            validator.validateWorld(buyerFull, true);
            assertThat(buyerFull.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_SPACE_IN_INVENTORY);

            PendingTransaction chestFull = worldTrade(SELL, player("Notch", UUID.randomUUID()));
            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(false);
            validator.validateWorld(chestFull, true);
            assertThat(chestFull.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_SPACE_IN_CHEST);

            when(inventoryService.fits(any(ItemStack[].class), any())).thenReturn(true);
            PendingTransaction sellerEmpty = worldTrade(SELL, player("Notch", UUID.randomUUID()));
            when(inventoryService.hasItems(any(), any())).thenReturn(false);
            validator.validateWorld(sellerEmpty, true);
            assertThat(sellerEmpty.getTransactionOutcome()).isEqualTo(TransactionOutcome.NOT_ENOUGH_STOCK_IN_INVENTORY);
        }
    }

    @Test
    void validateWorld_aWildcardShopChecksThePermissionOfTheVariationActuallyChosen() {
        for (Transaction.TransactionType type : new Transaction.TransactionType[] {BUY, SELL}) {
            try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
                ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("drink*");
                Player client = player("Notch", UUID.randomUUID());
                PendingTransaction ctx = worldTrade(type, client);
                when(adminBypass.has(any(), any())).thenReturn(true);
                when(items.getName(any(ItemStack.class))).thenReturn("carlton_dry_can");
                String node = (type == BUY
                                ? io.paradaux.chestshop.utils.Permissions.BUY_ID
                                : io.paradaux.chestshop.utils.Permissions.SELL_ID)
                        + "carlton_dry_can";
                when(client.isPermissionSet(node)).thenReturn(true);
                when(client.hasPermission(node)).thenReturn(false);

                validator.validateWorld(ctx, true);

                assertThat(ctx.getTransactionOutcome())
                        .as(type.name())
                        .isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
            }
        }
    }

    @Test
    void validateWorld_aWildcardVariationWithNoNameOrNoDenialIsAllowed() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            ss.when(() -> SignService.getItem(any(Sign.class))).thenReturn("drink*");
            PendingTransaction unnamed = worldTrade(BUY, player("Notch", UUID.randomUUID()));
            when(adminBypass.has(any(), any())).thenReturn(true);
            when(items.getName(any(ItemStack.class))).thenReturn(null);
            validator.validateWorld(unnamed, true);
            assertThat(unnamed.isCancelled()).isFalse();

            PendingTransaction named = worldTrade(BUY, player("Notch", UUID.randomUUID()));
            when(items.getName(any(ItemStack.class))).thenReturn("carlton_dry_can");
            validator.validateWorld(named, true);
            assertThat(named.isCancelled()).isFalse();
        }
    }

    @Test
    void validateWorld_firstPass_firesTheLegacyHookAndAsksTheRestrictedSignGate() {
        try (MockedStatic<io.paradaux.chestshop.integration.LegacyCompatibility> legacy =
                mockStatic(io.paradaux.chestshop.integration.LegacyCompatibility.class)) {
            PendingTransaction ctx = worldTrade(BUY, player("Notch", UUID.randomUUID()));

            validator.validateWorld(ctx, true);

            verify(restrictedSign).onPreTransaction(ctx);
            legacy.verify(() -> io.paradaux.chestshop.integration.LegacyCompatibility.beforeTrade(ctx));
        }
    }

    @Test
    void validateWorld_secondPass_doesNotFireTheLegacyHookAgainButStillAsksTheGate() {
        try (MockedStatic<io.paradaux.chestshop.integration.LegacyCompatibility> legacy =
                        mockStatic(io.paradaux.chestshop.integration.LegacyCompatibility.class);
                MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            PendingTransaction ctx = worldTrade(BUY, client);
            Sign live = liveSignOf(ctx, ss, "b5", "b5");
            Container container = mock(Container.class);
            when(container.getInventory()).thenReturn(ctx.getOwnerInventory());
            when(shopBlocks.liveContainer(live)).thenReturn(container);

            validator.validateWorld(ctx, false);

            assertThat(ctx.isCancelled()).isFalse();
            verify(restrictedSign).onPreTransaction(ctx);
            legacy.verify(() -> io.paradaux.chestshop.integration.LegacyCompatibility.beforeTrade(any()), never());
        }
    }

    @Test
    void validate_refusesAnArchivedFirmWalletAndRunsBothPartialFillHalves() {
        PendingTransaction closed = worldTrade(BUY, player("Notch", UUID.randomUUID()));
        economy.closedBusinessAccount = true;
        validateStaged(closed);
        assertThat(closed.getTransactionOutcome()).isEqualTo(TransactionOutcome.SHOP_ACCOUNT_CLOSED);

        economy.closedBusinessAccount = false;
        PendingTransaction partial = worldTrade(BUY, player("Notch", UUID.randomUUID()));
        when(config.isAllowPartialTransactions()).thenReturn(true);
        validateStaged(partial);
        verify(partialFill).adjustBuyWorld(partial);
        verify(partialFill).adjustSellWorld(partial);
        verify(partialFill).adjustBuyEconomy(partial);
        verify(partialFill).adjustSellEconomy(partial);
        verify(restrictedSign).onPreTransaction(partial);
    }

    @Test
    void validateWorld_secondPass_acceptsAShopThatIsStillTheSame() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            when(inventoryService.hasItems(any(), any())).thenReturn(true);
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            Sign live = liveSignOf(ctx, ss, "b5", "b5");
            Container container = mock(Container.class);
            when(container.getInventory()).thenReturn(ctx.getOwnerInventory());
            when(shopBlocks.liveContainer(live)).thenReturn(container);

            validator.validateWorld(ctx, false);

            assertThat(ctx.isCancelled()).isFalse();
        }
    }

    @Test
    void validateWorld_secondPass_rejectsAShopRepricedInTheMeantime() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            Sign live = liveSignOf(ctx, ss, "b5", "b1");
            sameChestBehind(live, ctx); // so only the new price can be what rejects it

            validator.validateWorld(ctx, false);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        }
    }

    @Test
    void validateWorld_secondPass_rejectsAShopWhoseChestWasReplaced() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            Sign live = liveSignOf(ctx, ss, "b5", "b5");
            Container replaced = mock(Container.class);
            when(replaced.getInventory()).thenReturn(mock(Inventory.class));
            when(shopBlocks.liveContainer(live)).thenReturn(replaced);

            validator.validateWorld(ctx, false);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        }
    }

    /** Paper builds a new inventory for a double chest on every read, and two of them are never equal. */
    @Test
    void validateWorld_secondPass_acceptsADoubleChestThatIsStillTheSame() {
        Inventory left = mock(Inventory.class);
        Inventory right = mock(Inventory.class);

        PendingTransaction ctx = secondPassOver(doubleChest(left, right), doubleChest(left, right));

        assertThat(ctx.isCancelled()).isFalse();
    }

    @Test
    void validateWorld_secondPass_rejectsADoubleChestThatChanged() {
        Inventory left = mock(Inventory.class);
        Inventory right = mock(Inventory.class);
        Inventory other = mock(Inventory.class);

        for (Inventory now : new Inventory[] {doubleChest(other, right), doubleChest(left, other), left}) {
            PendingTransaction ctx = secondPassOver(doubleChest(left, right), now);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        }
    }

    @Test
    void validateWorld_secondPass_rejectsASingleChestThatBecameADoubleChest() {
        Inventory left = mock(Inventory.class);

        PendingTransaction ctx = secondPassOver(left, doubleChest(left, mock(Inventory.class)));

        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
    }

    @Test
    void validateWorld_secondPass_rejectsAShopWhoseChestIsGone() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            liveSignOf(ctx, ss, "b5", "b5");
            // shopBlocks.findConnectedContainer(...) answers null

            validator.validateWorld(ctx, false);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        }
    }

    @Test
    void validateWorld_secondPass_rejectsAShopWhoseSignWasBroken() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            Block block = mock(Block.class);
            when(ctx.getSign().getBlock()).thenReturn(block);
            when(block.getState(false)).thenReturn(mock(org.bukkit.block.BlockState.class)); // not a sign any more

            validator.validateWorld(ctx, false);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        }
    }

    @Test
    void validateWorld_secondPass_rejectsAShopWhoseOwnerOrItemOrQuantityChanged() {
        for (String changed : new String[] {"owner", "item", "quantity"}) {
            try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
                Player client = player("Notch", UUID.randomUUID());
                setupWholeTradeConfig();
                PendingTransaction ctx = wholeTradeCtx(BUY, client);
                Sign live = liveSignOf(ctx, ss, "b5", "b5");
                sameChestBehind(live, ctx); // so only the changed sign line can be what rejects it
                switch (changed) {
                    case "owner" -> live.getLines()[0] = "Mallory";
                    case "item" -> live.getLines()[3] = "DIRT";
                    default -> live.getLines()[1] = "16";
                }

                validator.validateWorld(ctx, false);

                assertThat(ctx.getTransactionOutcome()).as(changed).isEqualTo(TransactionOutcome.INVALID_SHOP);
            }
        }
    }

    @Test
    void validateWorld_secondPass_rejectsAShopWhoseSignCanNoLongerBeRead() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            PendingTransaction ctx = wholeTradeCtx(BUY, client);
            Sign live = liveSignOf(ctx, ss, "b5", "b5");
            live.getLines()[1] = "Q";

            validator.validateWorld(ctx, false);

            assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.INVALID_SHOP);
        }
    }

    @Test
    void validateWorld_secondPass_keepsTheReasonAnEarlierCheckAlreadyGave() {
        Player client = player("Notch", UUID.randomUUID());
        setupWholeTradeConfig();
        PendingTransaction ctx = wholeTradeCtx(BUY, client);
        ctx.setCancelled(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);

        validator.validateWorld(ctx, false);

        assertThat(ctx.getTransactionOutcome()).isEqualTo(TransactionOutcome.CLIENT_DOES_NOT_HAVE_PERMISSION);
        org.mockito.Mockito.verifyNoInteractions(shopBlocks);
    }

    @Test
    void validateWorld_secondPass_anUnlimitedShopWithNoChestHasNoContainerToCompare() {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            Player client = player("Notch", UUID.randomUUID());
            setupWholeTradeConfig();
            Sign s = sign(location(mock(World.class)));
            when(signService.isAdminShop(s)).thenReturn(true);
            PendingTransaction ctx = pending(
                    BUY,
                    true,
                    s,
                    client,
                    owner(),
                    null,
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            liveSignOf(ctx, ss, "b5", "b5");

            validator.validateWorld(ctx, false);

            assertThat(ctx.isCancelled()).isFalse();
            org.mockito.Mockito.verifyNoInteractions(shopBlocks);
        }
    }

    private static DoubleChestInventory doubleChest(Inventory left, Inventory right) {
        DoubleChestInventory chest = mock(DoubleChestInventory.class);
        when(chest.getLeftSide()).thenReturn(left);
        when(chest.getRightSide()).thenReturn(right);
        return chest;
    }

    /** Runs the second pass over a trade priced against {@code before} whose shop now holds {@code now}. */
    private PendingTransaction secondPassOver(Inventory before, Inventory now) {
        try (MockedStatic<SignService> ss = mockStatic(SignService.class)) {
            setupWholeTradeConfig();
            when(inventoryService.hasItems(any(), any())).thenReturn(true);
            PendingTransaction ctx = pending(
                    BUY,
                    false,
                    sign(location(mock(World.class))),
                    player("Notch", UUID.randomUUID()),
                    owner(),
                    before,
                    new ItemStack[] {item(Material.STONE, 1)},
                    new BigDecimal("5"));
            Sign live = liveSignOf(ctx, ss, "b5", "b5");
            Container container = mock(Container.class);
            when(container.getInventory()).thenReturn(now);
            when(shopBlocks.liveContainer(live)).thenReturn(container);

            validator.validateWorld(ctx, false);
            return ctx;
        }
    }

    /** Makes the block under {@code ctx}'s sign a live sign whose price line differs, or not. */
    /** The shop's chest is still the one the trade was priced against. */
    private void sameChestBehind(Sign live, PendingTransaction ctx) {
        Container container = mock(Container.class);
        when(container.getInventory()).thenReturn(ctx.getOwnerInventory());
        when(shopBlocks.liveContainer(live)).thenReturn(container);
    }

    private Sign liveSignOf(PendingTransaction ctx, MockedStatic<SignService> ss, String pricedAt, String nowPriced) {
        Sign before = ctx.getSign();
        Sign live = mock(Sign.class);
        Block block = mock(Block.class);
        when(before.getBlock()).thenReturn(block);
        when(block.getState(false)).thenReturn(live);
        for (Sign s : new Sign[] {before, live}) {
            String[] lines = {"Alice", "1", s == before ? pricedAt : nowPriced, "STONE"};
            when(s.getLines()).thenReturn(lines);
            ss.when(() -> SignService.getOwner(lines)).thenCallRealMethod();
            ss.when(() -> SignService.getItem(lines)).thenCallRealMethod();
            ss.when(() -> SignService.getPrice(lines)).thenCallRealMethod();
            ss.when(() -> SignService.getQuantity(lines)).thenCallRealMethod();
        }
        ss.when(() -> SignService.getPrice(before)).thenReturn(pricedAt);
        ss.when(() -> SignService.getItem(before)).thenReturn("STONE");
        return live;
    }

    /**
     * Hand-written {@link io.paradaux.chestshop.services.EconomyService} double. It can't be a
     * Mockito mock: the interface's {@code bind(TreasuryApi, int, TaxApi)} forces ByteBuddy to load
     * Treasury API types that are deliberately absent from the test runtime. A concrete empty
     * {@code bind} body avoids that. Declared {@code private} so the JUnit Platform discovery scan
     * (which calls {@code getMethods()} on non-private test-source classes) skips it before it would
     * hit the same missing-type resolution. Behaviour is driven through public fields.
     */
    private static final class FakeEconomy implements io.paradaux.chestshop.services.EconomyService {
        boolean ownerEconomicallyActive = true;
        java.util.function.BiPredicate<java.util.UUID, java.math.BigDecimal> hasFunds = (u, a) -> true;
        java.util.function.Function<java.util.UUID, java.math.BigDecimal> balance = u -> java.math.BigDecimal.ZERO;
        boolean hasAccount = true;
        boolean closedBusinessAccount = false;
        int ledgerCalls = 0;
        boolean settleResult = true;

        @Override
        public void bind(
                io.paradaux.treasury.api.TreasuryApi treasury,
                int systemAccountId,
                io.paradaux.treasury.api.TaxApi taxApi) {
            /* unused headless */
        }

        @Override
        public String format(java.math.BigDecimal amount) {
            return amount.toPlainString();
        }

        @Override
        public boolean isOwnerEconomicallyActive(boolean unlimitedOwner) {
            return ownerEconomicallyActive;
        }

        @Override
        public boolean deposit(java.util.UUID target, java.math.BigDecimal amount, org.bukkit.World world) {
            return true;
        }

        @Override
        public boolean withdraw(java.util.UUID target, java.math.BigDecimal amount, org.bukkit.World world) {
            return true;
        }

        @Override
        public boolean hasFunds(java.util.UUID account, java.math.BigDecimal amount) {
            ledgerCalls++;
            return hasFunds.test(account, amount);
        }

        @Override
        public java.math.BigDecimal getBalance(java.util.UUID account) {
            return balance.apply(account);
        }

        @Override
        public boolean isClosedBusinessAccount(java.util.UUID account) {
            ledgerCalls++;
            return closedBusinessAccount;
        }

        @Override
        public boolean hasAccount(java.util.UUID account) {
            ledgerCalls++;
            return hasAccount;
        }

        @Override
        public io.paradaux.chestshop.services.EconomyService.SettleResult settle(
                java.math.BigDecimal amount,
                org.bukkit.entity.Player initiator,
                java.util.UUID partner,
                io.paradaux.chestshop.model.Transaction txn) {
            return settleResult
                    ? io.paradaux.chestshop.services.EconomyService.SettleResult.SETTLED
                    : io.paradaux.chestshop.services.EconomyService.SettleResult.REFUSED;
        }

        @Override
        public void migrateLegacyBusinessSign(io.paradaux.chestshop.model.Transaction event) {}
    }
}
