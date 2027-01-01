package io.paradaux.chestshop.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.services.ItemService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.SignService;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.api.ShopQueryApi;
import io.paradaux.treasury.api.market.ShopLocation;
import io.paradaux.treasury.api.market.ShopResult;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The pass that re-reads each registered shop sign's item after a data-version change and reports
 * the ones that now resolve differently (ADT-265). The scheduler is mocked: asynchronous work and
 * main-thread hand-offs run in place and the per-tick timer is pumped by hand.
 */
class ShopItemAuditServiceImplTest {

    private JavaPlugin plugin;
    private Server server;
    private BukkitScheduler scheduler;
    private PluginManager pluginManager;
    private MarketService market;
    private ShopQueryApi query;
    private ItemService items;
    private SignService signs;
    private Message message;
    private World world;
    private Player admin;
    private Player member;
    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private Runnable timer;
    private final Runnable afterSnapshot = mock(Runnable.class);
    private volatile boolean onWorker;
    private java.util.Deque<Runnable> deferredAsync;
    private ShopItemAuditServiceImpl service;
    private Field bukkitServer;
    private Server previousServer;

    @BeforeEach
    void wire() throws Exception {
        plugin = mock(JavaPlugin.class);
        server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);
        pluginManager = mock(PluginManager.class);
        market = mock(MarketService.class);
        query = mock(ShopQueryApi.class);
        items = mock(ItemService.class);
        signs = mock(SignService.class);
        message = mock(Message.class);
        world = mock(World.class);
        admin = mock(Player.class);
        member = mock(Player.class);

        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(pluginManager);
        when(server.getWorld("world")).thenReturn(world);
        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        lenient().when(server.getOnlinePlayers()).thenAnswer(inv -> List.of(admin, member));
        lenient().when(admin.hasPermission("ChestShop.admin")).thenReturn(true);
        lenient().when(market.enabled()).thenReturn(true);
        lenient().when(market.searchEnabled()).thenReturn(true);
        lenient().when(market.shopQuery()).thenReturn(query);
        lenient().when(signs.isValid(any(String[].class))).thenReturn(true);

        lenient()
                .when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class)))
                .thenAnswer(inv -> {
                    if (deferredAsync != null) {
                        deferredAsync.add(inv.getArgument(1));
                        return mock(BukkitTask.class);
                    }
                    onWorker = true;
                    try {
                        ((Runnable) inv.getArgument(1)).run();
                    } finally {
                        onWorker = false;
                    }
                    return mock(BukkitTask.class);
                });
        lenient().when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return mock(BukkitTask.class);
        });
        lenient()
                .when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong()))
                .thenAnswer(inv -> {
                    timer = inv.getArgument(1);
                    BukkitTask task = mock(BukkitTask.class);
                    when(task.getTaskId()).thenReturn(3);
                    return task;
                });

        bukkitServer = Bukkit.class.getDeclaredField("server");
        bukkitServer.setAccessible(true);
        previousServer = (Server) bukkitServer.get(null);
        bukkitServer.set(null, server);

        service = new ShopItemAuditServiceImpl(plugin, market, items, signs, message, clock::get);
    }

    @AfterEach
    void restore() throws Exception {
        bukkitServer.set(null, previousServer);
    }

    private static ShopResult row(int x, String itemKey) {
        return new ShopResult(
                "world",
                null,
                x,
                64,
                0,
                false,
                null,
                null,
                null,
                null,
                null,
                "DIAMOND_SWORD",
                itemKey,
                "n",
                false,
                null,
                BigDecimal.ONE,
                null,
                1,
                null,
                null,
                true,
                true);
    }

    /** A registered shop at (x, 64, 0) whose sign now names {@code itemLine}, resolving to key {@code now}. */
    private void shop(int x, String registeredKey, String itemLine, String now) {
        Sign sign = mock(Sign.class);
        when(sign.getLines()).thenReturn(new String[] {"Owner", "1", "B 10", itemLine});
        Block block = mock(Block.class);
        when(block.getState(false)).thenAnswer(inv -> {
            assertThat(onWorker).as("sign read on the main thread").isFalse();
            return sign;
        });
        when(world.getBlockAt(x, 64, 0)).thenReturn(block);
        ItemStack stack = mock(ItemStack.class);
        org.mockito.Mockito.doAnswer(inv -> {
                    assertThat(onWorker).as("item parse off the main thread").isTrue();
                    return now == null ? null : stack;
                })
                .when(items)
                .parse(itemLine);
        if (now != null) {
            when(market.itemKeyOf(stack)).thenAnswer(inv -> {
                assertThat(onWorker).as("item key off the main thread").isTrue();
                return now;
            });
        }
        rows.add(row(x, registeredKey));
    }

    private final java.util.ArrayList<ShopResult> rows = new java.util.ArrayList<>();

    private void run() {
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);
        for (int i = 0; i < 100 && timer != null && !finished(); i++) {
            timer.run();
        }
    }

    private boolean finished() {
        try {
            Field running = ShopItemAuditServiceImpl.class.getDeclaredField("running");
            running.setAccessible(true);
            return !((java.util.concurrent.atomic.AtomicBoolean) running.get(service)).get();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aSignWhoseItemNowResolvesDifferentlyIsCounted_andStaffAreTold() {
        shop(0, "Grass", "Grass", "Short_Grass");
        shop(1, "Diamond", "Diamond", "Diamond");

        run();

        assertThat(service.mismatchCount()).isEqualTo(1);
        verify(message).send(admin, "chestshop.item-audit.summary", "count", 1);
        verify(message, never()).send(eq(member), any(String.class), any(), any());
        verify(pluginManager).registerEvents(any(), eq(plugin));
    }

    @Test
    void aSignThatNoLongerResolvesToAnItemIsCounted() {
        shop(0, "Old_Name", "Old_Name", null);

        run();

        assertThat(service.mismatchCount()).isEqualTo(1);
    }

    /** What the registered key itself resolves to now. */
    private void registeredKeyHolds(String key, boolean sameItem) {
        ItemStack held = mock(ItemStack.class);
        when(held.isSimilar(any())).thenReturn(sameItem);
        when(items.parse(key)).thenReturn(held);
    }

    @Test
    void anotherCodeForTheSameItemIsNotADifference() {
        shop(0, "Potion#Fx", "Pot#Fx", "Potion#aB");
        registeredKeyHolds("Potion#Fx", true);

        run();

        assertThat(service.mismatchCount()).isZero();
    }

    @Test
    void aShopRegisteredWithoutACodeIsNotADifferenceOnceItsItemHasOne() {
        shop(0, "Potion#", "Potion#Fx", "Potion#aB");

        run();

        assertThat(service.mismatchCount()).isZero();
    }

    @Test
    void aCodeThatHoldsAnotherItemOrNoneIsStillCounted() {
        shop(0, "Potion#Fx", "Pot#Fx", "Potion#aB");
        registeredKeyHolds("Potion#Fx", false);
        shop(1, "Potion#Fy", "Pot#Fy", "Potion#aC");

        run();

        assertThat(service.mismatchCount()).isEqualTo(2);
    }

    @Test
    void aCodeUnderAnotherNameOrWithNoRegisteredKeyIsStillCounted() {
        shop(0, "Grass#Fx", "Grass#Fx", "Short_Grass#Fx");
        shop(1, null, "Potion#Fx", "Potion#Fx");

        run();

        assertThat(service.mismatchCount()).isEqualTo(2);
    }

    @Test
    void whenEverySignStillResolvesToItsRegisteredItem_nothingIsCountedOrSent() {
        shop(0, "Diamond", "Diamond", "Diamond");

        run();

        assertThat(service.mismatchCount()).isZero();
        verify(message, never()).send(any(Player.class), any(String.class), any(), any());
    }

    @Test
    void aChunkThatIsNotLoadedIsLeftUntilItLoads() {
        shop(0, "Grass", "Grass", "Short_Grass");
        when(world.isChunkLoaded(0, 0)).thenReturn(false);
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);

        for (int i = 0; i < 60; i++) {
            timer.run();
        }
        assertThat(service.mismatchCount()).isZero();

        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        for (int i = 0; i < 60; i++) {
            timer.run();
        }
        assertThat(service.mismatchCount()).isEqualTo(1);
    }

    @Test
    void signsAreCheckedInSmallBatchesPerTick() {
        for (int i = 0; i < ShopItemAuditServiceImpl.CHECKS_PER_TICK * 2; i++) {
            shop(i, "Grass", "Grass", "Short_Grass");
        }
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);

        timer.run(); // loads the chunk and checks the first batch
        assertThat(service.mismatchCount()).isEqualTo(ShopItemAuditServiceImpl.CHECKS_PER_TICK);
        timer.run();
        assertThat(service.mismatchCount()).isEqualTo(ShopItemAuditServiceImpl.CHECKS_PER_TICK * 2);
    }

    @Test
    void notificationsToStaffAreRateLimited_andLoggedRowsAreBounded() {
        for (int i = 0; i < ShopItemAuditServiceImpl.MAX_LOGGED + 5; i++) {
            shop(i, "Grass", "Grass", "Short_Grass");
        }

        run();

        assertThat(service.mismatchCount()).isEqualTo(ShopItemAuditServiceImpl.MAX_LOGGED + 5);
        verify(message).send(admin, "chestshop.item-audit.summary", "count", 1);
        verify(message, org.mockito.Mockito.times(1)).send(eq(admin), any(String.class), any(), any());
    }

    @Test
    void aSecondQueueWhileOneIsRunningIsIgnored() {
        shop(0, "Grass", "Grass", "Short_Grass");
        when(world.isChunkLoaded(0, 0)).thenReturn(false);
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);

        service.queue(afterSnapshot);
        service.queue(afterSnapshot);

        verify(query, org.mockito.Mockito.times(1)).activeShopLocations(null);
    }

    @Test
    void aRegistryReadFailureEndsThePassWithoutAnError() {
        when(query.activeShopLocations(null)).thenThrow(new IllegalStateException("registry unavailable"));

        service.queue(afterSnapshot);

        assertThat(finished()).isTrue();
        assertThat(timer).isNull();
    }

    @Test
    void aSignThatIsNoLongerAShopSignOrHoldsAWildcardIsSkipped() {
        shop(0, "Grass", "Grass", "Short_Grass");
        shop(1, "Grass", "Grass", "Short_Grass");
        shop(2, "Grass", "Grass*", "Short_Grass");
        shop(3, "Grass", "Grass", "Short_Grass");
        when(world.getBlockAt(0, 64, 0).getState(false)).thenReturn(mock(org.bukkit.block.Chest.class));
        when(signs.isValid(new String[] {"Owner", "1", "B 10", "Grass"})).thenReturn(false);

        run();

        assertThat(service.mismatchCount()).isZero();
    }

    @Test
    void aPlayerWhoJoinsAfterTheCheckFoundADifferenceIsToldIfStaff() {
        shop(0, "Grass", "Grass", "Short_Grass");
        run();
        org.mockito.ArgumentCaptor<org.bukkit.event.Listener> listener =
                org.mockito.ArgumentCaptor.forClass(org.bukkit.event.Listener.class);
        verify(pluginManager).registerEvents(listener.capture(), eq(plugin));
        Player late = mock(Player.class);
        when(late.hasPermission("ChestShop.admin")).thenReturn(true);

        try {
            java.lang.reflect.Method onJoin = listener.getValue()
                    .getClass()
                    .getDeclaredMethod("onJoin", org.bukkit.event.player.PlayerJoinEvent.class);
            onJoin.setAccessible(true);
            onJoin.invoke(listener.getValue(), joinOf(late));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }

        verify(message).send(late, "chestshop.item-audit.summary", "count", 1);
    }

    private static org.bukkit.event.player.PlayerJoinEvent joinOf(Player player) {
        org.bukkit.event.player.PlayerJoinEvent event = mock(org.bukkit.event.player.PlayerJoinEvent.class);
        when(event.getPlayer()).thenReturn(player);
        return event;
    }

    @Test
    void staffAreToldAgainOnceTheNoticeIntervalHasPassed() {
        for (int i = 0; i <= ShopItemAuditServiceImpl.CHECKS_PER_TICK; i++) {
            shop(i, "Grass", "Grass", "Short_Grass");
        }
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);

        timer.run();
        clock.addAndGet(ShopItemAuditServiceImpl.NOTIFY_INTERVAL_MILLIS);
        timer.run();
        for (int i = 0; i < 5; i++) {
            timer.run();
        }

        assertThat(service.mismatchCount()).isEqualTo(ShopItemAuditServiceImpl.CHECKS_PER_TICK + 1);
        verify(message).send(admin, "chestshop.item-audit.summary", "count", 1);
        verify(message)
                .send(admin, "chestshop.item-audit.summary", "count", ShopItemAuditServiceImpl.CHECKS_PER_TICK + 1);
    }

    @Test
    void aChunkInAWorldThatIsNotLoadedStaysQueued() {
        shop(0, "Grass", "Grass", "Short_Grass");
        when(server.getWorld("world")).thenReturn(null);
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);

        for (int i = 0; i < 60; i++) {
            timer.run();
        }

        assertThat(service.mismatchCount()).isZero();
    }

    @Test
    void discoveryMayStartOnlyAfterTheRegistryRowsAreRead() {
        shop(0, "Grass", "Grass", "Short_Grass");
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);

        service.queue(afterSnapshot);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(query, afterSnapshot);
        order.verify(query).shopsInChunk("world", 0, 0);
        order.verify(afterSnapshot).run();
    }

    @Test
    void discoveryStillStartsWhenTheRegistryCannotBeRead() {
        when(query.activeShopLocations(null)).thenThrow(new IllegalStateException("registry unavailable"));

        service.queue(afterSnapshot);

        verify(afterSnapshot).run();
    }

    @Test
    void discoveryStartsAtOnceWhenNoPassStarts() {
        when(market.searchEnabled()).thenReturn(false);

        service.queue(afterSnapshot);

        verify(afterSnapshot).run();
    }

    @Test
    void aRowWhoseChunkUnloadedBeforeItsSignWasReadIsQueuedAgain() {
        shop(0, "Grass", "Grass", "Short_Grass");
        // loaded when the chunk is selected, unloaded when the sign would be read, loaded after
        when(world.isChunkLoaded(0, 0)).thenReturn(true, false, true);
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);

        timer.run();
        assertThat(service.mismatchCount()).isZero();
        for (int i = 0; i < ShopItemAuditServiceImpl.CHUNK_SCAN_INTERVAL_TICKS; i++) {
            timer.run();
        }

        assertThat(service.mismatchCount()).isEqualTo(1);
        verify(world.getBlockAt(0, 64, 0), org.mockito.Mockito.times(1)).getState(false);
    }

    @Test
    void thePassStopsAfterItsTimeLimitAndChecksNothingMore() {
        shop(0, "Grass", "Grass", "Short_Grass");
        when(world.isChunkLoaded(0, 0)).thenReturn(false);
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);
        timer.run();
        assertThat(finished()).isFalse();

        clock.addAndGet(ShopItemAuditServiceImpl.MAX_PASS_MILLIS);
        timer.run();
        assertThat(finished()).isTrue();

        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        for (int i = 0; i < 60; i++) {
            timer.run();
        }
        assertThat(service.mismatchCount()).isZero();
    }

    @Test
    void afterTheTimeLimitThePassWaitsForBatchesWithAWorkerBeforeItFinishes() {
        shop(0, "Grass", "Grass", "Short_Grass");
        shop(1, "Old", "Old", "Old");
        when(query.activeShopLocations(null)).thenReturn(List.of(new ShopLocation("world", null, 0, 64, 0)));
        when(query.shopsInChunk("world", 0, 0)).thenReturn(rows);
        service.queue(afterSnapshot);
        deferredAsync = new java.util.ArrayDeque<>();
        timer.run(); // both signs are read; the worker has not run yet
        assertThat(deferredAsync).hasSize(1);

        clock.addAndGet(ShopItemAuditServiceImpl.MAX_PASS_MILLIS);
        timer.run();
        assertThat(finished()).as("a batch is still with a worker").isFalse();

        onWorkerRun(deferredAsync.remove());
        timer.run();
        assertThat(finished()).isTrue();
        assertThat(service.mismatchCount()).isEqualTo(1);
    }

    private void onWorkerRun(Runnable task) {
        onWorker = true;
        try {
            task.run();
        } finally {
            onWorker = false;
        }
    }

    @Test
    void anErrorWhileReadingTheRegistryStillReleasesDiscoveryOnce() {
        when(query.activeShopLocations(null)).thenThrow(new StackOverflowError("boom"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.queue(afterSnapshot))
                .isInstanceOf(StackOverflowError.class);

        verify(afterSnapshot, org.mockito.Mockito.times(1)).run();
        assertThat(finished()).isTrue();
    }

    @Test
    void nothingRunsWhenThePluginMarketIsDisabled() {
        when(market.enabled()).thenReturn(false);

        service.queue(afterSnapshot);

        verify(scheduler, never()).runTaskAsynchronously(any(), any(Runnable.class));
    }

    @Test
    void nothingRunsWhenTheRegistryIsOff() {
        when(market.searchEnabled()).thenReturn(false);

        service.queue(afterSnapshot);

        verify(scheduler, never()).runTaskAsynchronously(any(), any(Runnable.class));
    }
}
