package io.paradaux.chestshop.services.impl;

import static io.paradaux.chestshop.services.impl.PreviewServiceImpl.MAX_UPDATES_PER_TICK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.chestshop.model.ShopItem;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.treasury.api.ShopQueryApi;
import io.paradaux.treasury.api.market.ShopResult;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

/**
 * Floating item-preview lifecycle. ItemStack YAML round-trips run on a real MockBukkit server;
 * {@link ItemDisplay} spawning (unimplemented in MockBukkit) is driven through a mock World whose
 * {@code spawn} runs the production spawn-consumer for real against a mock display.
 */
class PreviewServiceImplTest {

    private int tick;
    private JavaPlugin plugin;
    private Server server;
    private World world;
    private ItemDisplay display;
    private MarketService marketService;
    private ShopQueryApi shopQuery;
    private PreviewServiceImpl preview;
    // The scheduler is driven by hand: tasks queue here until a test runs them.
    private final Deque<Runnable> asyncTasks = new ArrayDeque<>();
    private final Deque<Runnable> mainTasks = new ArrayDeque<>();

    @Test
    void configuredPreviewNameIsLiteralAndVisible() {
        var config = mock(io.paradaux.chestshop.model.config.ChestShopConfiguration.class);
        when(config.getPreviewNameFormat()).thenReturn("%world%: %x%, %y%, %z%");
        preview = new PreviewServiceImpl(
                plugin, marketService, new io.paradaux.chestshop.services.ShopDisplayService(plugin, config));
        preview.render("world", 1, 64, 3, new ItemStack(Material.DIAMOND));
        verify(display).customName(net.kyori.adventure.text.Component.text("world: 1, 64, 3"));
        verify(display).setCustomNameVisible(true);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        MockBukkit.mock(); // real Bukkit statics for ItemStack construction / YAML
        plugin = mock(JavaPlugin.class);
        server = mock(Server.class);
        world = mock(World.class);
        display = mock(ItemDisplay.class);
        when(display.isValid()).thenReturn(true);
        var displayedItem = new java.util.concurrent.atomic.AtomicReference<ItemStack>();
        org.mockito.Mockito.doAnswer(inv -> {
                    displayedItem.set(((ItemStack) inv.getArgument(0)).clone());
                    return null;
                })
                .when(display)
                .setItemStack(any());
        when(display.getItemStack()).thenAnswer(inv -> displayedItem.get().clone());
        when(plugin.getServer()).thenReturn(server);
        lenient().when(server.getWorld("world")).thenReturn(world);
        lenient().when(server.getWorld("nope")).thenReturn(null);
        lenient()
                .when(display.getTransformation())
                .thenReturn(new Transformation(
                        new Vector3f(), new Quaternionf(), new Vector3f(1, 1, 1), new Quaternionf()));
        lenient()
                .when(world.spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class)))
                .thenAnswer(inv -> {
                    Consumer<ItemDisplay> c = inv.getArgument(2);
                    c.accept(display);
                    return display;
                });
        marketService = mock(MarketService.class);
        shopQuery = mock(ShopQueryApi.class);
        lenient().when(marketService.searchEnabled()).thenReturn(true);
        lenient().when(marketService.shopQuery()).thenReturn(shopQuery);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        lenient().when(server.getScheduler()).thenReturn(scheduler);
        when(server.getCurrentTick()).thenAnswer(inv -> tick);
        when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), eq(1L))).thenAnswer(inv -> {
            mainTasks.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });
        lenient()
                .when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class)))
                .thenAnswer(inv -> {
                    asyncTasks.add(inv.getArgument(1));
                    return mock(BukkitTask.class);
                });
        lenient().when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            mainTasks.add(inv.getArgument(1));
            return mock(BukkitTask.class);
        });
        lenient().when(world.getName()).thenReturn("world");
        lenient().when(world.isChunkLoaded(1, 2)).thenReturn(true);
        var signBlock = mock(org.bukkit.block.Block.class);
        var liveSign = mock(org.bukkit.block.Sign.class);
        lenient().when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        lenient().when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(signBlock);
        lenient().when(signBlock.getType()).thenReturn(Material.OAK_SIGN);
        lenient().when(signBlock.getState(false)).thenReturn(liveSign);
        lenient().when(liveSign.getLines()).thenReturn(new String[] {"Seller", "1", "B 5", "Diamond"});
        preview = new PreviewServiceImpl(
                plugin,
                marketService,
                new io.paradaux.chestshop.services.ShopDisplayService(
                        plugin, new io.paradaux.chestshop.model.config.ChestShopConfiguration()),
                new io.paradaux.chestshop.services.FindPresentation(),
                new io.paradaux.chestshop.services.preview.EntityPreviewRenderer(plugin),
                () -> 0L);
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void renderDoesNotLoadAnUnloadedChunk() {
        when(world.isChunkLoaded(1, 2)).thenReturn(false);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        verifySpawns(0);
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
    }

    @Test
    void cleanupDropsPreviewWhenItsChunkHasUnloaded() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        when(world.isChunkLoaded(1, 2)).thenReturn(false);
        advanceCleanup(500);
        verify(display).remove();
        // Only rendering read the block; cleanup never reloads it.
        verify(world, times(1)).getBlockAt(16, 64, 32);
    }

    @Test
    void cleanupIsScheduledOnceAndCancelledOnShutdown() {
        var scheduler = server.getScheduler();
        var task = mock(BukkitTask.class);
        when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), eq(1L), eq(1L)))
                .thenReturn(task);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.render("world", 17, 64, 33, new ItemStack(Material.DIAMOND));
        verify(scheduler).runTaskTimer(eq(plugin), any(Runnable.class), eq(1L), eq(1L));
        preview.destroyAll();
        verify(task).cancel();
    }

    @Test
    void deletedSignCannotBeResurrectedByAnInFlightLookup() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        preview.refresh("world", 16, 64, 32);
        asyncTasks.poll().run();
        preview.destroy("world", 16, 64, 32);
        when(world.getBlockAt(16, 64, 32).getState(false)).thenReturn(mock(org.bukkit.block.BlockState.class));
        mainTasks.poll().run();
        verifySpawns(1);
    }

    @Test
    void externalSignEditRemovesOldPreviewAndWildcardDoesNotRenderFromStaleRegistry() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        var sign = (org.bukkit.block.Sign) world.getBlockAt(16, 64, 32).getState(false);
        when(sign.getLines()).thenReturn(new String[] {"Seller", "1", "B 5", "amethyst*"});
        advanceCleanup(500);
        verify(display).remove();
        preview.render(shopAt(16, 64, 32, true));
        verifySpawns(1);
    }

    @Test
    void deletedSignIsPrunedWithoutABreakEventButUnchangedSignIsKept() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        advanceCleanup(500);
        verify(display, never()).remove();
        when(world.getBlockAt(16, 64, 32).getState(false)).thenReturn(mock(org.bukkit.block.BlockState.class));
        advanceCleanup(500);
        verify(display).remove();
    }

    @Test
    void trackedPreviewsUseIdentityEqualityAndNeverHashTheItem() {
        var hashes = new java.util.concurrent.atomic.AtomicInteger();
        var item = new ItemStack(Material.DIAMOND) {
            @Override
            public int hashCode() {
                hashes.incrementAndGet();
                return super.hashCode();
            }

            @Override
            public boolean equals(Object o) {
                return super.equals(o);
            }
        };
        var handle = mock(io.paradaux.chestshop.services.preview.PreviewRenderer.Handle.class);
        var lines = List.of("a", "b", "c", "d");
        var first = new PreviewServiceImpl.TrackedPreview(handle, world, 1, 2, 3, lines, item, "n");
        var twin = new PreviewServiceImpl.TrackedPreview(handle, world, 1, 2, 3, lines, item, "n");
        var queue = new java.util.LinkedHashSet<PreviewServiceImpl.TrackedPreview>();
        queue.add(first);
        queue.add(twin);
        assertThat(queue).as("same-field previews are distinct entries").hasSize(2);
        assertThat(queue.remove(first)).isTrue();
        assertThat(queue).hasSize(1);
        assertThat(hashes.get())
                .as("queue operations must not hash the ItemStack")
                .isZero();
    }

    @Test
    void renderReadsTheSignLinesOnce() {
        var sign = (org.bukkit.block.Sign) world.getBlockAt(16, 64, 32).getState(false);
        org.mockito.Mockito.clearInvocations(sign);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        verify(sign, times(1)).getLines();
    }

    private void advanceCleanup(int ticks) {
        for (int tick = 0; tick < ticks; tick++) preview.pruneInvalid();
    }

    @Test
    void validationIsSpreadAcrossTwentyFiveSecondsWithoutRepeatedReads() {
        for (int x = 0; x < 1000; x++) {
            preview.render("world", x, 64, 0, new ItemStack(Material.DIAMOND));
        }
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(1);
        verify(world, times(2)).getBlockAt(anyInt(), anyInt(), anyInt());
        advanceCleanup(499);
        for (int x = 0; x < 1000; x++) verify(world).getBlockAt(x, 64, 0);
        advanceCleanup(500);
        for (int x = 0; x < 1000; x++) verify(world, times(2)).getBlockAt(x, 64, 0);
        verify(display, never()).remove();
    }

    @Test
    void aSinglePreviewIsNotRecheckedEverySecond() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(499);
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
        advanceCleanup(1);
        verify(world).getBlockAt(16, 64, 32);
    }

    @Test
    void destroyedAndUnloadedPreviewsLeaveTheValidationQueueImmediately() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.render("world", 32, 64, 32, new ItemStack(Material.DIAMOND));
        preview.destroy("world", 16, 64, 32);
        preview.destroyChunk("world", 2, 2);
        verify(display, times(2)).remove();
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(1000);
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
    }

    @Test
    void overloadedQueueCapsEachTickAndStillReachesTheTail() {
        ItemStack item = new ItemStack(Material.DIAMOND);
        for (int x = 0; x < 50_001; x++) {
            preview.render("world", x, 64, 0, item);
            if (x % 1000 == 0) org.mockito.Mockito.clearInvocations(world, display, server, plugin);
        }
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(1);
        verify(world, times(100)).getBlockAt(anyInt(), anyInt(), anyInt());
        advanceCleanup(499);
        verify(world, times(50_000)).getBlockAt(anyInt(), anyInt(), anyInt());
        verify(world, never()).getBlockAt(50_000, 64, 0);
        advanceCleanup(1);
        verify(world).getBlockAt(50_000, 64, 0);
    }

    @Test
    void replacementAndShutdownDoNotLeaveStaleValidationEntries() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(500);
        verify(world).getBlockAt(16, 64, 32);
        preview.destroyAll();
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(500);
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(499);
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
        advanceCleanup(1);
        verify(world).getBlockAt(16, 64, 32);
    }

    // ── render(worldName,...) ─────────────────────────────────────────────────

    @Test
    void reloadResizesExistingDisplaysWithoutRespawningOrChangingTheirVisibility() {
        var presentation = mock(io.paradaux.chestshop.services.FindPresentation.class);
        when(presentation.previewScale()).thenReturn(0.5f, 0.85f);
        preview = new PreviewServiceImpl(
                plugin,
                marketService,
                new io.paradaux.chestshop.services.ShopDisplayService(
                        plugin, new io.paradaux.chestshop.model.config.ChestShopConfiguration()),
                presentation);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        org.mockito.Mockito.clearInvocations(display, world);
        preview.resize();
        var transformation = org.mockito.ArgumentCaptor.forClass(Transformation.class);
        verify(display).setTransformation(transformation.capture());
        assertThat(transformation.getValue().getScale()).isEqualTo(new Vector3f(0.85f));
        verify(display, never()).remove();
        verify(display, never()).setVisibleByDefault(org.mockito.ArgumentMatchers.anyBoolean());
        verify(world, never()).spawn(any(Location.class), any(), any(Consumer.class));
    }

    @Test
    void render_noSuchWorld_isNoOp() {
        preview.render("nope", 0, 0, 0, new ItemStack(Material.DIAMOND));
        verify(world, never()).spawn(any(Location.class), any(), any(Consumer.class));
    }

    @Test
    void render_spawnsDisplay_andRunsTheSpawnConsumer() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        verify(world).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));
        verify(display).setItemStack(any());
        verify(display).setPersistent(false);
    }

    @Test
    void render_updatesExistingDisplayAtSamePosition() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.render("world", 16, 64, 32, new ItemStack(Material.STONE));
        verify(display, never()).remove();
        verifySpawns(1);
        verify(display).setItemStack(new ItemStack(Material.STONE));
    }

    @Test
    void render_hidesDisplayForOfflineAwareHiddenPlayers() {
        UUID online = UUID.randomUUID();
        UUID offline = UUID.randomUUID();
        Player onlinePlayer = mock(Player.class);
        when(server.getPlayer(online)).thenReturn(onlinePlayer);
        when(server.getPlayer(offline)).thenReturn(null);

        preview.applyPreference(playerWith(online), false); // marks 'online' preview-hidden
        preview.applyPreference(playerWith(offline), false); // marks 'offline' preview-hidden

        preview.render("world", 1, 2, 3, new ItemStack(Material.DIAMOND));

        verify(onlinePlayer).hideEntity(eq(plugin), eq(display)); // online hidden player honoured
        // offline resolves to null and is skipped without error
    }

    private Player playerWith(UUID id) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(id);
        return p;
    }

    // ── destroy / destroyChunk ────────────────────────────────────────────────

    @Test
    void destroy_unknownChunk_isNoOp() {
        preview.destroy("world", 999, 0, 999); // no chunk map at all
        verify(display, never()).remove();
    }

    @Test
    void destroy_knownChunkButUnknownPosition_isNoOp() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND)); // creates the chunk map
        preview.destroy("world", 17, 64, 33); // same chunk, different position -> no display
        verify(display, never()).remove();
    }

    @Test
    void destroy_removesTheDisplay() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.destroy("world", 16, 64, 32);
        verify(display).remove();
    }

    @Test
    void destroyChunk_removesAll_orNoOpsWhenAbsent() {
        preview.destroyChunk("world", 5, 5); // absent -> no-op branch
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.destroyChunk("world", 1, 2); // 16>>4=1, 32>>4=2
        verify(display).remove();
    }

    // ── applyPreference ───────────────────────────────────────────────────────

    @Test
    void applyPreference_hideThenShow_togglesEveryDisplay() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        Player p = playerWith(UUID.randomUUID());

        preview.applyPreference(p, false);
        verify(p).hideEntity(plugin, display);

        preview.applyPreference(p, true);
        verify(p).showEntity(plugin, display);
    }

    // ── render(ShopResult) ────────────────────────────────────────────────────

    @Test
    void renderShop_skipsWhenHologramDisabled() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.hologram()).thenReturn(false);
        preview.render(shop);
        verify(world, never()).spawn(any(Location.class), any(), any(Consumer.class));
    }

    @Test
    void renderShop_skipsWhenItemUnresolvable() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.hologram()).thenReturn(true);
        when(shop.material()).thenReturn("NOT_A_MATERIAL"); // toItemStack -> null
        preview.render(shop);
        verify(world, never()).spawn(any(Location.class), any(), any(Consumer.class));
    }

    @Test
    void renderShop_rendersResolvedItem() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.hologram()).thenReturn(true);
        when(shop.material()).thenReturn("DIAMOND");
        when(shop.world()).thenReturn("world");
        when(shop.signX()).thenReturn(16);
        when(shop.signY()).thenReturn(64);
        when(shop.signZ()).thenReturn(32);
        preview.render(shop);
        completeLookup();
        verify(world).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));
    }

    // ── destroyAll ────────────────────────────────────────────────────────────

    @Test
    void destroyAll_removesEveryTrackedDisplay_andForgetsThem() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.destroyAll();
        verify(display).remove();

        preview.destroy("world", 16, 64, 32); // no longer tracked -> nothing more to remove
        verify(display, times(1)).remove();
    }

    // ── registry lookups: loadChunk / loadAll / refresh ───────────────────────

    private ShopResult shopAt(int x, int y, int z, boolean hologram) {
        ShopResult shop = mock(ShopResult.class);
        lenient().when(shop.hologram()).thenReturn(hologram);
        lenient().when(shop.itemCustom()).thenReturn(false);
        lenient().when(shop.material()).thenReturn("DIAMOND");
        lenient().when(shop.world()).thenReturn("world");
        lenient().when(shop.signX()).thenReturn(x);
        lenient().when(shop.signY()).thenReturn(y);
        lenient().when(shop.signZ()).thenReturn(z);
        return shop;
    }

    /** What the registry answers for a chunk (the shops are built before the stubbing starts). */
    private void registry(String worldName, int chunkX, int chunkZ, ShopResult... shops) {
        when(shopQuery.shopsInChunk(worldName, chunkX, chunkZ)).thenReturn(List.of(shops));
    }

    /** Run the queued async query, then its main-thread hand-off. */
    private void completeLookup() {
        asyncTasks.poll().run();
        mainTasks.poll().run();
    }

    private void verifySpawns(int count) {
        verify(world, times(count)).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));
    }

    private void denseChunk(int count) {
        ShopResult[] shops = new ShopResult[count];
        for (int i = 0; i < count; i++) shops[i] = shopAt(16, 64 + i, 32, true);
        registry("world", 1, 2, shops);
        preview.loadChunk("world", 1, 2);
    }

    @Test
    void denseChunkDrainsAcrossTicksBeforeStartingTheNextBatch() {
        denseChunk(MAX_UPDATES_PER_TICK * 2 + 1);
        registry("world", 3, 3, shopAt(48, 64, 48, true));
        preview.loadChunk("world", 3, 3);
        completeLookup();
        verifySpawns(MAX_UPDATES_PER_TICK);
        assertThat(asyncTasks).isEmpty();
        tick++;
        mainTasks.remove().run();
        verifySpawns(MAX_UPDATES_PER_TICK * 2);
        tick++;
        mainTasks.remove().run();
        verifySpawns(MAX_UPDATES_PER_TICK * 2 + 1);
        completeLookup();
        verifySpawns(MAX_UPDATES_PER_TICK * 2 + 2);
        assertThat(mainTasks).isEmpty();
    }

    @Test
    void slowFirstRenderYieldsDespiteUnusedItemAllowance() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        preview = new PreviewServiceImpl(
                plugin,
                marketService,
                new io.paradaux.chestshop.services.ShopDisplayService(
                        plugin, new io.paradaux.chestshop.model.config.ChestShopConfiguration()),
                new io.paradaux.chestshop.services.FindPresentation(),
                new io.paradaux.chestshop.services.preview.EntityPreviewRenderer(plugin),
                clock::get);
        var original = world.getBlockAt(16, 64, 32);
        when(world.getBlockAt(16, 64, 32)).thenAnswer(call -> {
            clock.addAndGet(5_000_000L);
            return original;
        });
        denseChunk(2);
        completeLookup();
        verifySpawns(1);
        tick++;
        mainTasks.remove().run();
        verifySpawns(2);
    }

    @Test
    void sameTickCompletionsCannotEachUseAFreshBudget() {
        denseChunk(MAX_UPDATES_PER_TICK);
        completeLookup();
        registry("world", 3, 3, shopAt(48, 64, 48, true));
        preview.loadChunk("world", 3, 3);
        completeLookup();
        verifySpawns(MAX_UPDATES_PER_TICK);
        tick++;
        mainTasks.remove().run();
        verifySpawns(MAX_UPDATES_PER_TICK + 1);
    }

    @Test
    void unloadingAndReloadingMidBatchDiscardsOldPositions() {
        denseChunk(MAX_UPDATES_PER_TICK + 1);
        completeLookup();
        preview.destroyChunk("world", 1, 2);
        registry("world", 1, 2, shopAt(17, 100, 33, true));
        preview.loadChunk("world", 1, 2);
        tick++;
        mainTasks.remove().run();
        completeLookup();
        verify(world, never()).getBlockAt(16, 64 + MAX_UPDATES_PER_TICK, 32);
        verify(world).getBlockAt(17, 100, 33);
    }

    @Test
    void newerRefreshAndDestroySupersedeDelayedUpdates() {
        denseChunk(MAX_UPDATES_PER_TICK + 2);
        completeLookup();
        int tail = 64 + MAX_UPDATES_PER_TICK;
        preview.destroy("world", 16, tail, 32);
        preview.refresh("world", 16, tail + 1, 32);
        registry("world", 1, 2);
        tick++;
        mainTasks.remove().run();
        completeLookup();
        verifySpawns(MAX_UPDATES_PER_TICK);
    }

    @Test
    void resetInvalidatesPendingAndInFlightWork() {
        denseChunk(2);
        preview.loadChunk("world", 3, 3);
        asyncTasks.remove().run();
        preview.destroyAll();
        mainTasks.remove().run();
        verifySpawns(0);
        assertThat(asyncTasks).isEmpty();
        assertThat(mainTasks).isEmpty();
    }

    @Test
    void oversizedItemIsOnlyDecodedOnTheWorkerEvenWithoutACacheEntry() {
        ShopResult shop = shopAt(16, 64, 32, true);
        String data = "x".repeat(65537);
        when(shop.itemData()).thenReturn(data);
        registry("world", 1, 2, shop);
        ItemStack item = new ItemStack(Material.STONE);
        try (var decoder = org.mockito.Mockito.mockStatic(ShopItem.class)) {
            decoder.when(() -> ShopItem.decode("DIAMOND", data)).thenReturn(item);
            preview.loadChunk("world", 1, 2);
            decoder.verifyNoInteractions();
            asyncTasks.remove().run();
            decoder.verify(() -> ShopItem.decode("DIAMOND", data));
            verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());
            decoder.clearInvocations();
            mainTasks.remove().run();
            decoder.verifyNoInteractions();
            verify(display).setItemStack(item);
        }
    }

    @Test
    void cancellingQueuedTargetsPreservesOtherRequestsAndSkipsEmptyChunks() {
        preview.loadChunk("world", 3, 3); // hold the worker
        registry("world", 1, 2, shopAt(16, 64, 32, true), shopAt(17, 64, 33, true));
        preview.refresh("world", 16, 64, 32);
        preview.refresh("world", 17, 64, 33);
        preview.destroy("world", 16, 64, 32);
        preview.refresh("world", 80, 64, 80);
        preview.destroy("world", 80, 64, 80);
        completeLookup();
        completeLookup();
        verify(shopQuery, never()).shopsInChunk("world", 5, 5);
        verify(world, never()).getBlockAt(16, 64, 32);
        verify(world).getBlockAt(17, 64, 33);
        verifySpawns(1);
    }

    @Test
    void queuedWholeChunkRespectsRemovalAndExplicitReplacement() {
        preview.loadChunk("world", 3, 3);
        registry("world", 1, 2, shopAt(16, 64, 32, true), shopAt(17, 64, 33, true));
        preview.loadChunk("world", 1, 2);
        preview.destroy("world", 16, 64, 32);
        var replacement = shopAt(17, 64, 33, true);
        when(replacement.material()).thenReturn("STONE");
        preview.render(replacement);
        completeLookup();
        completeLookup();
        verify(world, never()).getBlockAt(16, 64, 32);
        verifySpawns(1);
        verify(display).setItemStack(new ItemStack(Material.STONE));
    }

    @Test
    void staleRegistryDataCannotRenderOverAWildcardOrMissingSign() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.STONE));
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        preview.refresh("world", 16, 64, 32);
        asyncTasks.remove().run();
        var sign = (org.bukkit.block.Sign) world.getBlockAt(16, 64, 32).getState(false);
        when(sign.getLines()).thenReturn(new String[] {"Seller", "1", "B 5", "amethyst*"});
        mainTasks.remove().run();
        verify(display).remove();
        when(world.getBlockAt(16, 64, 32).getState(false)).thenReturn(mock(org.bukkit.block.BlockState.class));
        preview.render(shopAt(16, 64, 32, true));
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        when(world.isChunkLoaded(1, 2)).thenReturn(false);
        preview.render(shopAt(16, 64, 32, true));
        preview.loadChunk("nope", 1, 2);
        assertThat(asyncTasks).isEmpty();
        verifySpawns(1);
    }

    @Test
    void largeBurstUsesBoundedQueriesAndDropsChunksThatUnloadWhileQueued() {
        preview.loadChunk("world", 0, 0);
        for (int i = 1; i <= 34; i++) preview.loadChunk("world", i, 0);
        preview.destroyChunk("world", 1, 0);
        completeLookup();
        completeLookup();
        verify(shopQuery, never()).shopsInChunk("world", 1, 0);
        verify(shopQuery).shopsInChunk("world", 33, 0);
        verify(shopQuery, never()).shopsInChunk("world", 34, 0);
        completeLookup();
        verify(shopQuery).shopsInChunk("world", 34, 0);
        assertThat(asyncTasks).isEmpty();
    }

    @Test
    void loadChunk_searchDisabled_queriesNothing() {
        when(marketService.searchEnabled()).thenReturn(false);
        preview.loadChunk("world", 1, 2);
        assertThat(asyncTasks).isEmpty();
    }

    @Test
    void loadChunk_rendersTheChunksShops() {
        registry("world", 1, 2, shopAt(16, 64, 32, true), shopAt(17, 64, 33, true));
        preview.loadChunk("world", 1, 2);
        verifySpawns(0); // nothing until the registry answers
        verify(marketService, never()).awaitWrites(); // never block the enqueueing server thread
        completeLookup();
        var order = org.mockito.Mockito.inOrder(marketService, shopQuery);
        order.verify(marketService).awaitWrites();
        order.verify(shopQuery).shopsInChunk("world", 1, 2);
        verifySpawns(2);
    }

    @Test
    void loadChunk_leavesAlreadyRenderedShopsAlone() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        registry("world", 1, 2, shopAt(16, 64, 32, true), shopAt(17, 64, 33, true));

        preview.loadChunk("world", 1, 2);
        completeLookup();

        verifySpawns(2); // the existing one + the missing one
        verify(display, never()).remove(); // no flicker: the tracked display wasn't replaced
    }

    @Test
    void loadChunk_chunkUnloadedBeforeTheAnswer_rendersNothing() {
        registry("world", 5, 5, shopAt(80, 64, 80, true));
        when(world.isChunkLoaded(5, 5)).thenReturn(false);
        preview.loadChunk("world", 5, 5);
        completeLookup();
        verifySpawns(0);
    }

    @Test
    void loadChunk_worldGoneBeforeTheAnswer_rendersNothing() {
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        preview.loadChunk("world", 1, 2);
        when(server.getWorld("world")).thenReturn(null);
        completeLookup();
        verifySpawns(0);
    }

    @Test
    void loadChunk_registryFailure_isSwallowed_andLaterLookupsStillRun() {
        ShopResult shop = shopAt(16, 64, 32, true);
        when(shopQuery.shopsInChunk("world", 1, 2))
                .thenThrow(new RuntimeException("db down"))
                .thenReturn(List.of(shop));
        preview.loadChunk("world", 1, 2);
        completeLookup();
        verifySpawns(0);

        preview.loadChunk("world", 1, 2); // the failed lookup released the in-flight slot
        completeLookup();
        verifySpawns(1);
    }

    @Test
    void lookups_areSerialised_aBurstQueuesBehindTheOneInFlight() {
        // Registry reads share Treasury's connection pool: a burst of chunk loads must not
        // open a query each — one async task at a time, the backlog answered as one batch.
        when(world.isChunkLoaded(3, 3)).thenReturn(true);
        when(world.isChunkLoaded(4, 4)).thenReturn(true);
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        registry("world", 3, 3, shopAt(48, 64, 48, true));
        registry("world", 4, 4, shopAt(64, 64, 64, true));

        preview.loadChunk("world", 1, 2);
        preview.loadChunk("world", 3, 3);
        preview.loadChunk("world", 4, 4);
        preview.loadChunk("world", 4, 4); // duplicate request collapses
        assertThat(asyncTasks).hasSize(1); // only the first is in flight

        completeLookup();
        verifySpawns(1);
        assertThat(asyncTasks).hasSize(1); // the backlog went out as one follow-up task

        completeLookup();
        verifySpawns(3);
        verify(shopQuery, times(1)).shopsInChunk("world", 4, 4);
        assertThat(asyncTasks).isEmpty();
    }

    @Test
    void loadAll_queuesEveryLoadedChunk() {
        Chunk a = mock(Chunk.class);
        when(a.getX()).thenReturn(1);
        when(a.getZ()).thenReturn(2);
        Chunk b = mock(Chunk.class);
        when(b.getX()).thenReturn(3);
        when(b.getZ()).thenReturn(3);
        when(server.getWorlds()).thenReturn(List.of(world));
        when(world.getLoadedChunks()).thenReturn(new Chunk[] {a, b});
        when(world.isChunkLoaded(3, 3)).thenReturn(true);
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        registry("world", 3, 3, shopAt(48, 64, 48, true));

        preview.loadAll();
        completeLookup();
        completeLookup();

        verifySpawns(2);
    }

    @Test
    void refresh_rendersOnlyTheRequestedShop() {
        registry("world", 1, 2, shopAt(16, 64, 32, true), shopAt(17, 64, 33, true));
        preview.refresh("world", 17, 64, 33);
        completeLookup();
        verifySpawns(1);
    }

    @Test
    void refresh_replacesAnExistingDisplay() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.STONE));
        registry("world", 1, 2, shopAt(16, 64, 32, true));

        preview.refresh("world", 16, 64, 32);
        completeLookup();

        verify(display, never()).remove();
        verifySpawns(1);
        verify(display).setItemStack(new ItemStack(Material.DIAMOND));
    }

    @Test
    void refresh_dropsTheDisplayWhenTheHologramIsOff_orTheShopIsGone() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.STONE));
        registry("world", 1, 2, shopAt(16, 64, 32, false));
        preview.refresh("world", 16, 64, 32);
        completeLookup();
        verify(display).remove();
        verifySpawns(1); // hologram off -> not re-rendered

        preview.render("world", 16, 64, 32, new ItemStack(Material.STONE));
        registry("world", 1, 2); // no longer registered
        preview.refresh("world", 16, 64, 32);
        completeLookup();
        verify(display, times(2)).remove();
        verifySpawns(2);
    }

    @Test
    void unchangedRefreshKeepsEntityAndAvoidsMetadataUpdates() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        preview.refresh("world", 16, 64, 32);
        completeLookup();
        verifySpawns(1);
        verify(display, never()).remove();
        verify(display, times(1)).setItemStack(any());
    }

    @Test
    void wildcardRegistryRowNeverDecodesItemData() {
        var sign = (org.bukkit.block.Sign) world.getBlockAt(16, 64, 32).getState(false);
        when(sign.getLines()).thenReturn(new String[] {"Seller", "1", "B 5", "amethyst*"});
        try (var decoder = org.mockito.Mockito.mockStatic(ShopItem.class)) {
            preview.render(shopAt(16, 64, 32, true));
            decoder.verifyNoInteractions();
        }
        verifySpawns(0);
    }

    @Test
    void queuedSignRefreshesShareOneChunkQueryButKeepTheirTargets() {
        registry("world", 3, 3);
        registry("world", 1, 2, shopAt(16, 64, 32, true), shopAt(17, 64, 33, true), shopAt(18, 64, 34, true));
        preview.loadChunk("world", 3, 3); // hold the query slot while refreshes accumulate
        preview.refresh("world", 16, 64, 32);
        preview.refresh("world", 17, 64, 33);
        completeLookup();
        completeLookup();
        verify(shopQuery, times(1)).shopsInChunk("world", 1, 2);
        verifySpawns(2); // the unrequested third sign remains untouched
    }

    @Test
    void externallyRemovedDisplayIsRecreated() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        when(display.isValid()).thenReturn(false);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        verifySpawns(2);
    }

    @Test
    void editedSignUpdatesValidationSnapshotWithoutRespawning() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        var sign = (org.bukkit.block.Sign) world.getBlockAt(16, 64, 32).getState(false);
        when(sign.getLines()).thenReturn(new String[] {"Seller", "1", "B 10", "Diamond"});
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        advanceCleanup(500);
        verify(display, never()).remove();
        verifySpawns(1);
    }

    @Test
    void invalidRegistryItemRemovesPreviousPreview() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        var shop = shopAt(16, 64, 32, true);
        when(shop.material()).thenReturn("NOT_A_MATERIAL");
        preview.render(shop);
        completeLookup();
        verify(display).remove();
        verifySpawns(1);
    }

    @Test
    void failedSharedQueryPreservesPreviewsAndCanBeRetried() {
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        registry("world", 3, 3);
        when(shopQuery.shopsInChunk("world", 1, 2)).thenThrow(new IllegalStateException("offline"));
        preview.loadChunk("world", 3, 3);
        preview.refresh("world", 16, 64, 32);
        preview.refresh("world", 17, 64, 33);
        completeLookup();
        completeLookup();
        verify(shopQuery, times(1)).shopsInChunk("world", 1, 2);
        verify(display, never()).remove();
        org.mockito.Mockito.doReturn(List.of()).when(shopQuery).shopsInChunk("world", 1, 2);
        preview.refresh("world", 16, 64, 32);
        completeLookup();
        verify(display).remove();
    }

    @Test
    void targetedRefreshChecksRegistryWorldIdentity() {
        UUID worldId = UUID.randomUUID();
        when(world.getUID()).thenReturn(worldId);
        var shop = shopAt(16, 64, 32, true);
        when(shop.worldUuid()).thenReturn(worldId);
        registry("world", 1, 2, shop);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.refresh("world", 16, 64, 32);
        completeLookup();
        verify(display, never()).remove();
        when(shop.worldUuid()).thenReturn(UUID.randomUUID());
        preview.refresh("world", 16, 64, 32);
        completeLookup();
        verify(display).remove();
        verifySpawns(1);
    }

    // ── toItemStack (static, all branches) ────────────────────────────────────

    private static String yamlFor(ItemStack item) {
        YamlConfiguration yc = new YamlConfiguration();
        yc.set("item", item);
        return yc.saveToString();
    }

    @Test
    void toItemStack_customWithValidData_returnsStoredItem() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.itemData()).thenReturn(yamlFor(new ItemStack(Material.DIAMOND_SWORD)));
        ItemStack out = ShopItem.decode(shop.material(), shop.itemData());
        assertThat(out).isNotNull();
        assertThat(out.getType()).isEqualTo(Material.DIAMOND_SWORD);
    }

    @Test
    void toItemStack_customButDataHasNoItemKey_fallsBackToMaterial() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.itemData()).thenReturn("other: 1"); // loads, but no "item" key -> null
        when(shop.material()).thenReturn("STONE");
        assertThat(ShopItem.decode(shop.material(), shop.itemData()).getType()).isEqualTo(Material.STONE);
    }

    @Test
    void toItemStack_customButBrokenYaml_fallsBackToMaterial() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.itemData()).thenReturn("::: not : valid : yaml :::"); // loadFromString throws
        when(shop.material()).thenReturn("STONE");
        assertThat(ShopItem.decode(shop.material(), shop.itemData()).getType()).isEqualTo(Material.STONE);
    }

    @Test
    void toItemStack_customButNullData_usesMaterial() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.itemData()).thenReturn(null);
        when(shop.material()).thenReturn("STONE");
        assertThat(ShopItem.decode(shop.material(), shop.itemData()).getType()).isEqualTo(Material.STONE);
    }

    @Test
    void toItemStack_vanilla_usesMaterial() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.material()).thenReturn("STONE");
        assertThat(ShopItem.decode(shop.material(), shop.itemData()).getType()).isEqualTo(Material.STONE);
    }

    @Test
    void toItemStack_invalidMaterial_returnsNull() {
        ShopResult shop = mock(ShopResult.class);
        when(shop.material()).thenReturn("NOPE");
        assertThat(ShopItem.decode(shop.material(), shop.itemData())).isNull();
    }

    @Test
    void render_previousWorldGeneration_doesNotSpawnDisplay() {
        ShopResult shop = shopAt(16, 64, 32, true);
        when(world.getUID()).thenReturn(java.util.UUID.randomUUID());
        when(shop.worldUuid()).thenReturn(java.util.UUID.randomUUID());
        preview.render(shop);
        verify(world, never()).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));
    }

    @Test
    void render_matchingWorldGeneration_spawnsDisplay() {
        ShopResult shop = shopAt(16, 64, 32, true);
        java.util.UUID id = java.util.UUID.randomUUID();
        when(world.getUID()).thenReturn(id);
        when(shop.worldUuid()).thenReturn(id);
        preview.render(shop);
        completeLookup();
        verify(world).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));
    }

    @Test
    void loadChunk_worldReplacedDuringQuery_dropsEvenRowsWithoutUuid() {
        when(world.getUID()).thenReturn(java.util.UUID.randomUUID());
        registry("world", 1, 2, shopAt(16, 64, 32, true));
        preview.loadChunk("world", 1, 2);
        asyncTasks.remove().run();
        when(world.getUID()).thenReturn(java.util.UUID.randomUUID());
        mainTasks.remove().run();
        verify(world, never()).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));
    }

    // ── packet-entity mode (PAR-591) ──────────────────────────────────────────

    private final io.paradaux.chestshop.services.preview.RecordingSender sender =
            new io.paradaux.chestshop.services.preview.RecordingSender();
    private final java.util.concurrent.atomic.AtomicInteger entityIds =
            new java.util.concurrent.atomic.AtomicInteger(500);

    private Player viewer(String name) {
        Player p = mock(Player.class);
        when(p.getName()).thenReturn(name);
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        return p;
    }

    private void packetMode() {
        when(world.getUID()).thenReturn(UUID.randomUUID());
        preview = new PreviewServiceImpl(
                plugin,
                marketService,
                new io.paradaux.chestshop.services.ShopDisplayService(
                        plugin, new io.paradaux.chestshop.model.config.ChestShopConfiguration()),
                new io.paradaux.chestshop.services.FindPresentation(),
                new io.paradaux.chestshop.services.preview.PacketPreviewRenderer(
                        sender, w -> entityIds.getAndIncrement()));
    }

    @Test
    void packetMode_createUpdateRemoveReachOnlyPlayersViewingTheChunk() {
        packetMode();
        Player near = viewer("near");
        Player far = viewer("far");
        preview.playerChunkLoaded(near, world, 1, 2);
        preview.playerChunkLoaded(far, world, 9, 9);

        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        assertThat(sender.sent).containsExactly("spawn:near:500");
        verify(world, never()).spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class));

        sender.clear();
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND)); // unchanged: nothing sent
        preview.render("world", 16, 64, 32, new ItemStack(Material.EMERALD));
        assertThat(sender.sent).containsExactly("update:near:500");

        sender.clear();
        preview.destroy("world", 16, 64, 32);
        assertThat(sender.sent).containsExactly("destroy:near:500");
    }

    @Test
    void packetMode_chunkSentLaterGetsExistingPreviews_andUnloadForgetsThem() {
        packetMode();
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        Player p = viewer("p");
        preview.playerChunkLoaded(p, world, 1, 2);
        assertThat(sender.sent).containsExactly("spawn:p:500");
        sender.clear();
        preview.playerChunkUnloaded(p, world, 1, 2);
        assertThat(sender.sent).containsExactly("destroy:p:500");
    }

    @Test
    void packetMode_toggleQuitRespawnWorldChangeAndDisable() {
        packetMode();
        Player p = viewer("p");
        preview.playerChunkLoaded(p, world, 1, 2);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        sender.clear();

        preview.applyPreference(p, false);
        assertThat(sender.sent).containsExactly("destroy:p:500");
        sender.clear();
        preview.applyPreference(p, true);
        assertThat(sender.sent).containsExactly("spawn:p:500");

        sender.clear();
        preview.playerRespawned(p);
        preview.playerLeftWorld(p, world);
        preview.destroyChunk("world", 1, 2);
        assertThat(sender.sent).isEmpty(); // nothing tracked for p any more

        preview.playerChunkLoaded(p, world, 1, 2);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        sender.clear();
        preview.destroyAll();
        assertThat(sender.sent).containsExactly("destroy:p:501");

        preview.playerChunkLoaded(p, world, 1, 2);
        preview.playerQuit(p);
        sender.clear();
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void packetMode_sweepSkipsPreviewsNobodyCanSeeAndChecksWhenAPlayerArrives() {
        packetMode();
        for (int x = 0; x < 1000; x++) {
            preview.render("world", x, 64, 0, new ItemStack(Material.DIAMOND));
        }
        org.mockito.Mockito.clearInvocations(world);
        advanceCleanup(500);
        verify(world, never()).getBlockAt(anyInt(), anyInt(), anyInt());

        preview.playerChunkLoaded(viewer("p"), world, 0, 0); // chunk x 0..15 -> 16 previews are observed
        advanceCleanup(500);
        verify(world, times(16)).getBlockAt(anyInt(), anyInt(), anyInt());
    }

    @Test
    void packetMode_sweepRemovesPreviewWhoseSignWasReplacedWithoutAnyReadOfItsText() {
        packetMode();
        preview.playerChunkLoaded(viewer("p"), world, 1, 2);
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        sender.clear();
        when(world.getBlockAt(16, 64, 32).getType()).thenReturn(Material.STONE);
        org.mockito.Mockito.clearInvocations(world.getBlockAt(16, 64, 32));
        advanceCleanup(500);
        assertThat(sender.sent).containsExactly("destroy:p:500");
        verify(world.getBlockAt(16, 64, 32), never()).getState(false);
    }

    @Test
    void packetMode_loadAllSeedsPlayersAlreadyOnline() {
        packetMode();
        Player p = viewer("p");
        when(p.getWorld()).thenReturn(world);
        when(p.getSentChunkKeys()).thenReturn(java.util.Set.of((1L & 0xFFFFFFFFL) | (2L << 32)));
        when(server.getOnlinePlayers()).thenAnswer(inv -> List.of(p));
        when(server.getWorlds()).thenReturn(List.of());
        preview.render("world", 16, 64, 32, new ItemStack(Material.DIAMOND));
        preview.loadAll();
        assertThat(sender.sent).containsExactly("spawn:p:500");
    }

    // ── the service tells the renderer about the player's client and about shutdown ─────────────

    private io.paradaux.chestshop.services.preview.PreviewRenderer rendererMock() {
        var renderer = mock(io.paradaux.chestshop.services.preview.PreviewRenderer.class);
        preview = new PreviewServiceImpl(
                plugin,
                marketService,
                new io.paradaux.chestshop.services.ShopDisplayService(
                        plugin, new io.paradaux.chestshop.model.config.ChestShopConfiguration()),
                new io.paradaux.chestshop.services.FindPresentation(),
                renderer);
        return renderer;
    }

    @Test
    void whatTheClientIsToldAboutChunksWorldsRespawnsAndQuitsReachesTheRenderer() {
        var renderer = rendererMock();
        Player player = mock(Player.class);

        preview.playerChunkLoaded(player, world, 3, -4);
        preview.playerChunkUnloaded(player, world, 5, 6);
        preview.playerLeftWorld(player, world);
        preview.playerRespawned(player);
        preview.playerQuit(player);
        preview.applyPreference(player, false);

        verify(renderer).chunkSent(player, world, 3, -4);
        verify(renderer).chunkForgotten(player, world, 5, 6);
        verify(renderer).worldLeft(player, world);
        verify(renderer).forgetPlayer(player);
        verify(renderer).playerQuit(player);
        verify(renderer).applyPreference(player, false);
        verify(renderer, never()).clear();
    }

    @Test
    void destroyAllClearsTheRendererAndForgetsEveryPreviewItTracked() {
        var renderer = rendererMock();
        var handle = mock(io.paradaux.chestshop.services.preview.PreviewRenderer.Handle.class);
        when(renderer.show(
                        any(),
                        eq(world),
                        anyInt(),
                        anyInt(),
                        anyInt(),
                        any(),
                        any(),
                        org.mockito.ArgumentMatchers.anyFloat()))
                .thenReturn(handle);
        when(renderer.isValid(handle)).thenReturn(true);
        preview.render("world", 1, 64, 3, new ItemStack(Material.DIAMOND));

        preview.destroyAll();

        verify(renderer).clear();
        // Nothing is tracked any more, so destroying the old position hides nothing a second time.
        preview.destroy("world", 1, 64, 3);
        verify(renderer, never()).hide(handle);
    }
}
