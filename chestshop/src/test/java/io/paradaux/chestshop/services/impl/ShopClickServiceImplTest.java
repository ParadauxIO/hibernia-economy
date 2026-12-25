package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.dialogs.ShopVariantsMenu;
import io.paradaux.chestshop.model.Account;
import io.paradaux.chestshop.model.PendingTransaction;
import io.paradaux.chestshop.model.config.ChestShopConfiguration;
import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.EconomyService;
import io.paradaux.chestshop.services.ProtectionService;
import io.paradaux.chestshop.services.ShopBlockService;
import io.paradaux.chestshop.services.ShopVariantsService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.chestshop.services.TradeScheduler;
import io.paradaux.chestshop.services.TransactionService;
import io.paradaux.chestshop.support.ManualTradeScheduler;
import io.paradaux.chestshop.support.ServerTest;
import io.paradaux.chestshop.support.TestConfigs;
import io.paradaux.hibernia.framework.curator.MenuManager;
import io.paradaux.hibernia.framework.i18n.Message;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.DyeColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

/**
 * The staged shop click: what is decided on the main thread, what on a worker, and what happens when the
 * answer is back. A {@link ManualTradeScheduler} runs each hand-off when the test says so, so every
 * interleaving is deterministic. The sign is a mock, so the face the player is looking at is controlled.
 */
class ShopClickServiceImplTest extends ServerTest {

    private static final Action RIGHT = Action.RIGHT_CLICK_BLOCK;
    private static final Action LEFT = Action.LEFT_CLICK_BLOCK;

    private ChestShopConfiguration config;
    private AccountService accounts;
    private EconomyService economy;
    private TransactionService transactions;
    private ShopVariantsService variants;
    private MenuManager menus;
    private ProtectionService protection;
    private ShopBlockService shopBlocks;
    private Message message;
    private ManualTradeScheduler scheduler;
    private io.paradaux.chestshop.services.BusinessAccountService business;
    private ShopClickServiceImpl service;

    private World world;
    private Block block;
    private Sign sign;
    private SignSide face;
    private String[] lines;
    private PlayerMock real;
    private Player player;
    private Account sellerAccount;

    @BeforeEach
    void setUpClicks() {
        config = TestConfigs.defaults();
        accounts = mock(AccountService.class);
        business = mock(io.paradaux.chestshop.services.BusinessAccountService.class);
        economy = mock(EconomyService.class);
        transactions = mock(TransactionService.class);
        variants = mock(ShopVariantsService.class);
        menus = mock(MenuManager.class);
        protection = mock(ProtectionService.class);
        shopBlocks = mock(ShopBlockService.class);
        message = mock(Message.class);
        scheduler = ManualTradeScheduler.manual();
        service = build(scheduler);

        world = server.addSimpleWorld("shops");
        lines = new String[] {"Seller", "2", "B 10", "DIAMOND"};
        face = mock(SignSide.class);
        when(face.getColor()).thenReturn(DyeColor.BLACK);
        sign = mock(Sign.class);
        block = mock(Block.class);
        when(block.getState()).thenReturn(sign);
        when(block.getWorld()).thenReturn(world);
        when(block.getLocation()).thenAnswer(call -> new Location(world, 0, 64, 0));
        when(sign.getBlock()).thenReturn(block);
        when(sign.getWorld()).thenReturn(world);
        when(sign.getLocation()).thenAnswer(call -> new Location(world, 0, 64, 0));
        when(sign.getLines()).thenAnswer(call -> lines.clone());
        when(sign.getInteractableSideFor(any(org.bukkit.entity.Entity.class))).thenReturn(Side.BACK);
        when(sign.getSide(Side.BACK)).thenReturn(face);

        real = spy(server.addPlayer("Clicker"));
        real.teleport(new Location(world, 1, 64, 0));
        player = real;
        sellerAccount = new Account("Seller", "Seller", UUID.randomUUID());
        when(accounts.resolveAccount("Seller")).thenReturn(sellerAccount);
        when(protection.canAccess(any(Player.class), any(Block.class))).thenReturn(true);
        when(protection.canAccess(any(Block.class), any(Player.class), anyBoolean()))
                .thenReturn(true);
    }

    private ShopClickServiceImpl build(TradeScheduler tradeScheduler) {
        return new ShopClickServiceImpl(
                accounts,
                economy,
                transactions,
                variants,
                menus,
                protection,
                shopBlocks,
                new SignService(config),
                config,
                message,
                tradeScheduler,
                new ShopAccessCheck(tradeScheduler, accounts, business));
    }

    private void click(Action action) {
        service.click(player, block, sign, action);
    }

    /** Run every stage of the queued clicks, in order: ledger reads on a worker, outcomes on main. */
    private void settle() {
        scheduler.runAll();
    }

    private void holding(Material material, int amount) {
        player.getInventory().setItemInMainHand(new ItemStack(material, amount));
    }

    private void staff() {
        when(accounts.isOwnerName(player, "Seller")).thenReturn(true);
        when(accounts.canAccessName(player, "Seller")).thenReturn(true);
        when(accounts.canUseName(player, io.paradaux.chestshop.utils.Permissions.OTHER_NAME_DESTROY, "Seller"))
                .thenReturn(true);
    }

    private void unthrottled() {
        TestConfigs.with(config, "shopInteractionInterval", 0);
    }

    private void withChestOpenAllowed() {
        TestConfigs.with(config, "allowSignChestOpen", true);
    }

    private Container container() {
        Container container = mock(Container.class);
        Inventory inventory = chest(27);
        when(container.getInventory()).thenReturn(inventory);
        Block containerBlock = mock(Block.class);
        when(container.getBlock()).thenReturn(containerBlock);
        when(shopBlocks.findConnectedContainer(any(Sign.class))).thenReturn(container);
        return container;
    }

    private PendingTransaction tradeWillBePrepared() {
        PendingTransaction pending = mock(PendingTransaction.class);
        doReturn(pending).when(transactions).prepare(any(), any(), any(), any(), any(), any());
        return pending;
    }

    // ── nothing is read on the main thread ─────────────────────────────────────────────────────

    @Test
    void businessClickSharesItsResolutionWithTheDecisionButNotTheNextPlayerAction() {
        lines[0] = "B:7";
        var firm = new Account("Store", "B:7", UUID.randomUUID());
        when(accounts.resolveAccount("B:7")).thenReturn(firm);
        when(accounts.isOwnerName(player, "B:7")).thenAnswer(call -> {
            assertThat(ShopAccessCheck.current("B:7").account()).isSameAs(firm);
            return true;
        });
        when(accounts.canUseName(player, io.paradaux.chestshop.utils.Permissions.OTHER_NAME_DESTROY, "B:7"))
                .thenReturn(true);
        holding(Material.OAK_SIGN, 1);
        click(RIGHT);
        verify(accounts, never()).resolveAccount("B:7");
        settle();
        verify(accounts).resolveAccount("B:7");
        verify(accounts).isOwnerName(player, "B:7");
        assertThat(ShopAccessCheck.current("B:7")).isNull();
    }

    @Test
    void theClickItselfReadsNoLedgerAndLeavesTheDecisionToAWorker() {
        staff();

        click(RIGHT);

        verifyNoInteractions(accounts, economy, transactions);
        assertThat(scheduler.pendingAsync()).isEqualTo(1);
        assertThat(scheduler.pendingMain()).isZero();
    }

    /** Runs each worker stage on a thread of its own, so a test can tell where the ledger was read. */
    private static final class TaggedScheduler implements TradeScheduler {
        static final String WORKER = "tagged-ledger-worker";
        final Deque<Runnable> main = new ArrayDeque<>();

        @Override
        public void async(Runnable task) {
            Thread worker = new Thread(task, WORKER);
            worker.start();
            try {
                worker.join();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void main(Runnable task) {
            synchronized (main) {
                main.add(task);
            }
        }

        @Override
        public void close() {}
    }

    @Test
    void everyTreasuryAndBusinessCallRunsOnTheWorkerNeverOnTheCallingThread() {
        var tagged = new TaggedScheduler();
        service = build(tagged);
        List<String> ledger = Collections.synchronizedList(new ArrayList<>());
        when(accounts.isOwnerName(any(), any())).thenAnswer(call -> {
            ledger.add(Thread.currentThread().getName());
            return false;
        });
        when(accounts.canAccessName(any(), any())).thenAnswer(call -> {
            ledger.add(Thread.currentThread().getName());
            return false;
        });
        when(accounts.resolveAccount(any())).thenAnswer(call -> {
            ledger.add(Thread.currentThread().getName());
            return sellerAccount;
        });
        PendingTransaction pending = tradeWillBePrepared();

        click(RIGHT);
        Runnable outcome;
        synchronized (tagged.main) {
            outcome = tagged.main.poll();
        }
        outcome.run();

        assertThat(ledger).isNotEmpty().containsOnly(TaggedScheduler.WORKER);
        verify(transactions).submit(pending);
    }

    @Test
    void theClosedShopLookupAlsoRunsOnTheWorker() {
        var tagged = new TaggedScheduler();
        service = build(tagged);
        staff();
        List<String> ledger = Collections.synchronizedList(new ArrayList<>());
        when(economy.isClosedBusinessAccount(any())).thenAnswer(call -> {
            ledger.add(Thread.currentThread().getName());
            return true;
        });

        click(RIGHT);
        Runnable outcome;
        synchronized (tagged.main) {
            outcome = tagged.main.poll();
        }
        outcome.run();

        assertThat(ledger).containsExactly(TaggedScheduler.WORKER);
        verify(message).send(player, "chestshop.SHOP_ACCOUNT_CLOSED");
    }

    // ── the owner (or staff) and a sign item ───────────────────────────────────────────────────

    @Test
    void anOwnerHoldingASignReopensTheEditorOnTheFaceTheyAreLookingAt() {
        staff();
        holding(Material.OAK_SIGN, 1);

        click(RIGHT);
        verify(player, never()).openSign(any(), any());
        settle();

        verify(player).openSign(sign, Side.BACK);
        verifyNoInteractions(transactions);
    }

    @Test
    void aFirmShopClickReadsOnlyStockAccessUnlessItCanOpenTheSignEditor() {
        lines[0] = "B:7";
        var firm = new Account("Store", "B:7", UUID.randomUUID());
        when(accounts.resolveAccount("B:7")).thenReturn(firm);
        var stock = io.paradaux.chestshop.services.BusinessAccountService.Action.STOCK;
        var destroy = io.paradaux.chestshop.services.BusinessAccountService.Action.DESTROY;

        holding(Material.DIAMOND, 1);
        click(RIGHT);
        settle();

        verify(business).canAccessBusinessAccount(real.getUniqueId(), firm, stock);
        verify(business, never()).canAccessBusinessAccount(real.getUniqueId(), firm, destroy);
    }

    @Test
    void aFirmShopClickWithASignInHandAlsoReadsTheAuthorityToDestroyTheShop() {
        lines[0] = "B:7";
        var firm = new Account("Store", "B:7", UUID.randomUUID());
        when(accounts.resolveAccount("B:7")).thenReturn(firm);
        var stock = io.paradaux.chestshop.services.BusinessAccountService.Action.STOCK;
        var destroy = io.paradaux.chestshop.services.BusinessAccountService.Action.DESTROY;

        holding(Material.OAK_SIGN, 1);
        click(RIGHT);
        settle();

        verify(business).canAccessBusinessAccount(real.getUniqueId(), firm, stock);
        verify(business).canAccessBusinessAccount(real.getUniqueId(), firm, destroy);
    }

    @Test
    void staffWithStockAccessButNoDestroyAuthorityDoNotGetTheSignEditor() {
        staff();
        when(accounts.canUseName(player, io.paradaux.chestshop.utils.Permissions.OTHER_NAME_DESTROY, "Seller"))
                .thenReturn(false);
        holding(Material.OAK_SIGN, 1);

        click(RIGHT);
        settle();

        verify(player, never()).openSign(any(), any());
    }

    @Test
    void aWaxedSignIsNotReopened() {
        staff();
        holding(Material.OAK_SIGN, 1);
        when(sign.isWaxed()).thenReturn(true);

        click(RIGHT);
        settle();

        verify(player, never()).openSign(any(), any());
    }

    @Test
    void theSignItemMustStillBeInHandWhenTheAnswerIsBack() {
        staff();
        holding(Material.OAK_SIGN, 1);

        click(RIGHT);
        holding(Material.STONE, 1);
        settle();

        verify(player, never()).openSign(any(), any());
    }

    // ── dyes and inks ──────────────────────────────────────────────────────────────────────────

    @Test
    void anOwnerDyesTheFaceAndSpendsOneDye() {
        staff();
        holding(Material.RED_DYE, 3);

        click(RIGHT);
        verify(face, never()).setColor(any());
        settle();

        verify(face).setColor(DyeColor.RED);
        verify(sign).update();
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(2);
    }

    @Test
    void theLastDyeIsConsumedAndACreativeOwnerSpendsNone() {
        staff();
        unthrottled();
        holding(Material.RED_DYE, 1);
        click(RIGHT);
        settle();
        assertThat(player.getInventory().getItemInMainHand().getType()).isEqualTo(Material.AIR);

        real.setGameMode(GameMode.CREATIVE);
        holding(Material.RED_DYE, 1);
        click(RIGHT);
        settle();

        verify(face, times(2)).setColor(DyeColor.RED);
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(1);
    }

    @Test
    void aDyeThatChangesNothingIsNotConsumed() {
        staff();
        when(face.getColor()).thenReturn(DyeColor.RED);
        holding(Material.RED_DYE, 2);

        click(RIGHT);
        settle();

        verify(face, never()).setColor(any());
        verify(sign, never()).update();
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(2);
    }

    @Test
    void glowInkLightsTheFaceUnlessItAlreadyGlows() {
        staff();
        unthrottled();
        holding(Material.GLOW_INK_SAC, 2);
        click(RIGHT);
        settle();
        verify(face).setGlowingText(true);
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(1);

        when(face.isGlowingText()).thenReturn(true);
        click(RIGHT);
        settle();

        verify(face, times(1)).setGlowingText(true);
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(1);
    }

    @Test
    void inkRemovesTheGlowOnlyFromAGlowingFace() {
        staff();
        unthrottled();
        holding(Material.INK_SAC, 2);
        click(RIGHT);
        settle();
        verify(face, never()).setGlowingText(anyBoolean());
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(2);

        when(face.isGlowingText()).thenReturn(true);
        click(RIGHT);
        settle();

        verify(face).setGlowingText(false);
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isEqualTo(1);
    }

    @Test
    void aWaxedSignOrAChangedHandTakesNoDye() {
        staff();
        unthrottled();
        holding(Material.RED_DYE, 2);
        when(sign.isWaxed()).thenReturn(true);
        click(RIGHT);
        settle();
        when(sign.isWaxed()).thenReturn(false);
        click(RIGHT);
        holding(Material.STONE, 1);
        settle();

        verify(face, never()).setColor(any());
        verify(sign, never()).update();
    }

    @Test
    void withSignDyingOffAnOwnerWithADyeGetsTheOrdinaryOwnerTreatment() {
        staff();
        TestConfigs.with(config, "signDying", false);
        holding(Material.RED_DYE, 2);

        click(RIGHT);
        settle();

        verify(face, never()).setColor(any());
        verify(message).send(player, "chestshop.TRADE_DENIED_ACCESS_PERMS");
    }

    @Test
    void aCustomerWithADyeJustTrades() {
        PendingTransaction pending = tradeWillBePrepared();
        holding(Material.RED_DYE, 2);

        click(RIGHT);
        settle();

        verify(face, never()).setColor(any());
        verify(transactions).submit(pending);
    }

    // ── the owner's chest, and the owner who may not trade ─────────────────────────────────────

    @Test
    void anOwnerOpensTheShopChest() {
        staff();
        withChestOpenAllowed();
        container();

        click(RIGHT);
        verify(player, never()).openInventory(any(Inventory.class));
        settle();

        verify(player).openInventory(any(Inventory.class));
        verifyNoInteractions(transactions);
    }

    @Test
    void staffWithAccessButNotOwnershipOpenTheChestToo() {
        when(accounts.canAccessName(player, "Seller")).thenReturn(true);
        withChestOpenAllowed();
        container();

        click(RIGHT);
        settle();

        verify(player).openInventory(any(Inventory.class));
    }

    @Test
    void theChestStaysShutWithoutAContainerOrWhenAProtectionPluginSaysNo() {
        staff();
        withChestOpenAllowed();
        unthrottled();
        click(RIGHT);
        settle();
        verify(message).send(player, "chestshop.NO_CHEST_DETECTED");

        Container container = container();
        when(protection.canAccess(any(Player.class), eq(block))).thenReturn(false);
        click(RIGHT);
        settle();
        when(protection.canAccess(any(Player.class), eq(block))).thenReturn(true);
        var containerBlock = container.getBlock();
        when(protection.canAccess(any(Player.class), eq(containerBlock))).thenReturn(false);
        click(RIGHT);
        settle();

        verify(player, never()).openInventory(any(Inventory.class));
    }

    @Test
    void sneakingInAVehicleOrBreakingTheSignLeavesTheOwnerAlone() {
        staff();
        withChestOpenAllowed();
        container();
        unthrottled();

        click(LEFT); // allowLeftClickDestroying is on by default
        settle();
        doReturn(true).when(player).isSneaking();
        click(RIGHT);
        settle();
        doReturn(false).when(player).isSneaking();
        doReturn(true).when(player).isInsideVehicle();
        click(RIGHT);
        settle();

        verify(player, never()).openInventory(any(Inventory.class));
        verifyNoInteractions(transactions);
        verify(message, never()).send(any(Player.class), any(String.class));
    }

    @Test
    void aLeftClickOpensTheChestWhenBreakingByHandIsOff() {
        staff();
        withChestOpenAllowed();
        container();
        TestConfigs.with(config, "allowLeftClickDestroying", false);

        click(LEFT);
        settle();

        verify(player).openInventory(any(Inventory.class));
    }

    @Test
    void aCreativeOwnerIsTreatedLikeAnyOwnerWhoMayNotTradeWhenCreativeIsIgnored() {
        staff();
        withChestOpenAllowed();
        container();
        real.setGameMode(GameMode.CREATIVE);

        click(RIGHT);
        settle();

        verify(player, never()).openInventory(any(Inventory.class));
        verify(message).send(player, "chestshop.TRADE_DENIED_ACCESS_PERMS");
    }

    @Test
    void anOwnerWhoMayNotOpenTheChestIsToldWhyTheyCannotTrade() {
        staff();

        click(RIGHT);
        verify(message, never()).send(any(Player.class), any(String.class));
        settle();

        verify(message).send(player, "chestshop.TRADE_DENIED_ACCESS_PERMS");
        verifyNoInteractions(transactions);
    }

    @Test
    void aShopWhoseFirmWalletWasClosedSaysSo() {
        staff();
        when(economy.isClosedBusinessAccount(sellerAccount.getUuid())).thenReturn(true);

        click(RIGHT);
        settle();

        verify(message).send(player, "chestshop.SHOP_ACCOUNT_CLOSED");
        verify(message, never()).send(player, "chestshop.TRADE_DENIED_ACCESS_PERMS");
    }

    @Test
    void anOwnerOfAShopWhoseAccountCannotBeFoundIsToldTheOrdinaryReason() {
        staff();
        when(accounts.resolveAccount("Seller")).thenReturn(null);

        click(RIGHT);
        settle();

        verify(message).send(player, "chestshop.TRADE_DENIED_ACCESS_PERMS");
        verifyNoInteractions(economy);
    }

    // ── customers ──────────────────────────────────────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(
            value = Action.class,
            names = {"RIGHT_CLICK_BLOCK", "LEFT_CLICK_BLOCK"})
    void aCustomersClickIsQueuedAsATradeWithTheOwnerAccountResolvedOffMain(Action action) {
        PendingTransaction pending = mock(PendingTransaction.class);
        when(transactions.prepare(sellerAccount, sign, player, action, null, null))
                .thenReturn(pending);

        service.click(player, block, sign, action);
        verifyNoInteractions(transactions);
        settle();

        verify(transactions).submit(pending);
    }

    @Test
    void aTradeThatCannotBePreparedSubmitsNothing() {
        click(RIGHT);
        settle();

        verify(transactions, never()).submit(any());
    }

    @Test
    void anOwnerWithoutAccessToTheirOwnShopTradesLikeACustomer() {
        when(accounts.isOwnerName(player, "Seller")).thenReturn(true);
        PendingTransaction pending = tradeWillBePrepared();

        click(RIGHT);
        settle();

        verify(transactions).submit(pending);
    }

    @Test
    void anAdminShopOffersEvenStaffATrade() {
        lines[0] = "Admin Shop";
        staff();
        PendingTransaction pending = tradeWillBePrepared();

        click(RIGHT);
        settle();

        verify(transactions).submit(pending);
    }

    @Test
    void withIgnoreAccessPermsOffAMerelyPermittedPlayerIsACustomer() {
        TestConfigs.with(config, "ignoreAccessPerms", false);
        when(accounts.canAccessName(player, "Seller")).thenReturn(true);
        PendingTransaction pending = tradeWillBePrepared();

        click(RIGHT);
        settle();

        verify(transactions).submit(pending);
    }

    @Test
    void protectionPluginsThatAgreeLetACustomerTrade() {
        TestConfigs.with(config, "checkAccessForShopUse", true);
        PendingTransaction pending = tradeWillBePrepared();

        click(RIGHT);
        settle();

        verify(transactions).submit(pending);
    }

    @Test
    void protectionPluginsCanRefuseACustomer() {
        TestConfigs.with(config, "checkAccessForShopUse", true);
        when(protection.canAccess(any(Block.class), any(Player.class), eq(true)))
                .thenReturn(false);

        click(RIGHT);
        settle();

        verify(message).send(player, "chestshop.TRADE_DENIED");
        verifyNoInteractions(transactions);
    }

    @Test
    void aWildcardShopOpensTheVariantsMenuInsteadOfTrading() {
        lines[3] = "drink*";
        var selection = new ShopVariantsService.Selection(block, "drink*", RIGHT, List.of());
        when(variants.choices(sign, player, RIGHT)).thenReturn(selection);

        click(RIGHT);
        settle();

        verify(menus).open(player, ShopVariantsMenu.class, selection);
        verify(transactions, never()).prepare(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aWildcardShopWithNothingToChooseFromOpensNoMenu() {
        lines[3] = "drink*";

        click(RIGHT);
        settle();

        verifyNoInteractions(menus);
    }

    // ── the world moves on while the ledger is read ────────────────────────────────────────────

    @Test
    void aChangedSignABrokenSignOrAPlayerWhoLeftDoNothing() {
        staff();
        withChestOpenAllowed();
        container();
        unthrottled();

        click(RIGHT);
        lines[2] = "B 99";
        settle();

        click(RIGHT);
        lines[2] = "B 10";
        when(block.getState()).thenReturn(mock(BlockState.class));
        settle();
        when(block.getState()).thenReturn(sign);

        click(RIGHT);
        doReturn(false).when(player).isOnline();
        settle();

        verify(player, never()).openInventory(any(Inventory.class));
        verifyNoInteractions(transactions);
        verify(message, never()).send(any(Player.class), any(String.class));
    }

    @Test
    void aPlayerWhoWalkedAwayWhileTheLedgerWasReadIsNotActedOn() {
        staff();
        withChestOpenAllowed();
        container();

        click(RIGHT);
        real.teleport(new Location(world, 40, 64, 0));
        settle();

        verify(player, never()).openInventory(any(Inventory.class));
    }

    @Test
    void aPlayerInAnotherWorldWhileTheLedgerWasReadIsNotActedOn() {
        staff();
        withChestOpenAllowed();
        container();

        click(RIGHT);
        real.teleport(server.addSimpleWorld("elsewhere").getSpawnLocation());
        settle();

        verify(player, never()).openInventory(any(Inventory.class));
    }

    @Test
    void aClickThatCouldNotReadTheLedgerTellsThePlayerAndFreesTheQueue() {
        unthrottled();
        when(accounts.isOwnerName(any(), any())).thenThrow(new IllegalStateException("db down"));
        click(RIGHT);
        settle();
        verify(message).send(player, "chestshop.TRADE_FAILED");

        doReturn(false).when(accounts).isOwnerName(any(), any());
        PendingTransaction pending = tradeWillBePrepared();
        click(RIGHT);
        settle();

        verify(transactions).submit(pending);
    }

    @Test
    void anOutcomeThatThrowsDoesNotBlockTheNextClick() {
        unthrottled();
        when(transactions.prepare(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("boom"));
        click(RIGHT);
        settle();

        PendingTransaction pending = tradeWillBePrepared();
        click(RIGHT);
        settle();

        verify(transactions).submit(pending);
    }

    // ── access is read live, and in order ──────────────────────────────────────────────────────

    @Test
    void accessRevokedBetweenTwoClicksIsSeenByTheSecond() {
        unthrottled();
        withChestOpenAllowed();
        container();
        staff();
        click(RIGHT);
        settle();
        verify(player).openInventory(any(Inventory.class));

        when(accounts.isOwnerName(player, "Seller")).thenReturn(false);
        when(accounts.canAccessName(player, "Seller")).thenReturn(false);
        PendingTransaction pending = tradeWillBePrepared();
        click(RIGHT);
        settle();

        verify(player, times(1)).openInventory(any(Inventory.class));
        verify(transactions).submit(pending);
    }

    @Test
    void accessRevokedWhileASecondClickWaitsIsSeenWhenItsTurnComes() {
        unthrottled();
        withChestOpenAllowed();
        container();
        staff();
        click(RIGHT);
        click(RIGHT);
        // The second click has read nothing yet: it waits behind the first.
        assertThat(scheduler.pendingAsync()).isEqualTo(1);

        scheduler.runAsync();
        when(accounts.isOwnerName(player, "Seller")).thenReturn(false);
        when(accounts.canAccessName(player, "Seller")).thenReturn(false);
        PendingTransaction pending = tradeWillBePrepared();
        settle();

        verify(player, times(1)).openInventory(any(Inventory.class));
        verify(transactions).submit(pending);
    }

    @Test
    void aPlayersClicksReachTheTradeQueueInClickOrderWhateverTheirLedgerReadsTake() {
        unthrottled();
        PendingTransaction first = mock(PendingTransaction.class);
        PendingTransaction second = mock(PendingTransaction.class);
        PendingTransaction third = mock(PendingTransaction.class);
        when(transactions.prepare(any(), any(), any(), any(), any(), any())).thenReturn(first, second, third);

        click(RIGHT);
        click(RIGHT);
        click(RIGHT);
        // Only the first is being read; the others cannot overtake it.
        assertThat(scheduler.pendingAsync()).isEqualTo(1);
        assertThat(scheduler.pendingMain()).isZero();
        settle();

        var order = inOrder(transactions);
        order.verify(transactions).submit(first);
        order.verify(transactions).submit(second);
        order.verify(transactions).submit(third);
    }

    @Test
    void aShopsClicksAreOrderedAcrossPlayersButOtherShopsAndPlayersAreNotHeldUp() {
        unthrottled();
        PlayerMock otherReal = spy(server.addPlayer("Other"));
        otherReal.teleport(new Location(world, 1, 64, 0));
        Player other = otherReal;

        click(RIGHT);
        service.click(other, block, sign, RIGHT);
        assertThat(scheduler.pendingAsync()).isEqualTo(1); // same shop: the second waits its turn

        Block elsewhere = mock(Block.class);
        when(elsewhere.getLocation()).thenAnswer(call -> new Location(world, 5, 64, 5));
        service.click(player, elsewhere, sign, RIGHT);
        // The first player's click at another shop waits behind their own first click, the other player's
        // behind the shop; nothing new may start yet.
        assertThat(scheduler.pendingAsync()).isEqualTo(1);

        scheduler.runAsync();
        scheduler.runMain();
        // Both are now at the head of their queues: the other player at this shop, and the first player at the
        // other shop.
        assertThat(scheduler.pendingAsync()).isEqualTo(2);
    }

    @Test
    void unrelatedPlayersAtUnrelatedShopsStartAtOnce() {
        unthrottled();
        PlayerMock otherReal = spy(server.addPlayer("Other"));
        otherReal.teleport(new Location(world, 1, 64, 0));
        Player other = otherReal;
        Block elsewhere = mock(Block.class);
        when(elsewhere.getLocation()).thenAnswer(call -> new Location(world, 5, 64, 5));

        click(RIGHT);
        service.click(other, elsewhere, sign, RIGHT);

        assertThat(scheduler.pendingAsync()).isEqualTo(2);
    }

    // ── the click throttle, on main, before any of it ──────────────────────────────────────────

    @Test
    void aSecondClickInsideTheIntervalIsDroppedBeforeAnythingIsQueued() {
        click(RIGHT);
        click(RIGHT);

        assertThat(scheduler.pendingAsync()).isEqualTo(1);
        settle();
        verify(accounts, times(1)).isOwnerName(player, "Seller");
    }

    @Test
    void aPlayerBeyondTheirQueueHasTheExcessClicksDroppedSilently() {
        unthrottled();
        AtomicInteger prepared = new AtomicInteger();
        when(transactions.prepare(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            prepared.incrementAndGet();
            return null;
        });

        for (int i = 0; i < TradeFlights.MAX_PER_PLAYER + 3; i++) {
            click(RIGHT);
        }
        settle();

        assertThat(prepared.get()).isEqualTo(TradeFlights.MAX_PER_PLAYER);
    }
}
