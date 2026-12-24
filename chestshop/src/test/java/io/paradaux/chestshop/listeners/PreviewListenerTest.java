package io.paradaux.chestshop.listeners;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent;
import io.paradaux.chestshop.services.FindPresentation;
import io.paradaux.chestshop.services.MarketResyncService;
import io.paradaux.chestshop.services.MarketService;
import io.paradaux.chestshop.services.PreviewService;
import org.bukkit.Chunk;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The player-chunk events drive the main-thread-only preview registry. Paper fires them on the main
 * thread, but a fork with async chunk sending may not, so off-thread events must be moved onto the
 * main thread, and a deferred event for a player who has since quit must be dropped.
 */
class PreviewListenerTest {

    private Server server;
    private BukkitScheduler scheduler;
    private JavaPlugin plugin;
    private PreviewService previews;
    private PreviewListener listener;
    private MarketService market;
    private FindPresentation presentation;
    private MarketResyncService resync;
    private Player player;
    private World world;
    private Chunk chunk;

    @BeforeEach
    void setUp() {
        server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);
        plugin = mock(JavaPlugin.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(server.getScheduler()).thenReturn(scheduler);
        previews = mock(PreviewService.class);
        market = mock(MarketService.class);
        presentation = mock(FindPresentation.class);
        resync = mock(MarketResyncService.class);
        listener = new PreviewListener(plugin, previews, market, presentation, resync);
        player = mock(Player.class);
        world = mock(World.class);
        chunk = mock(Chunk.class);
        when(world.getName()).thenReturn("shops");
        when(chunk.getWorld()).thenReturn(world);
        when(chunk.getX()).thenReturn(3);
        when(chunk.getZ()).thenReturn(-4);
    }

    private PlayerChunkLoadEvent load() {
        PlayerChunkLoadEvent event = mock(PlayerChunkLoadEvent.class);
        when(event.getChunk()).thenReturn(chunk);
        when(event.getPlayer()).thenReturn(player);
        return event;
    }

    private PlayerChunkUnloadEvent unload() {
        PlayerChunkUnloadEvent event = mock(PlayerChunkUnloadEvent.class);
        when(event.getChunk()).thenReturn(chunk);
        when(event.getPlayer()).thenReturn(player);
        return event;
    }

    private Runnable scheduled() {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTask(eq(plugin), task.capture());
        return task.getValue();
    }

    @Test
    void chunkEventsOnTheMainThreadAreHandledImmediately() {
        when(server.isPrimaryThread()).thenReturn(true);

        listener.onPlayerChunkLoad(load());
        listener.onPlayerChunkUnload(unload());

        verify(previews).playerChunkLoaded(player, world, 3, -4);
        verify(previews).playerChunkUnloaded(player, world, 3, -4);
        verifyNoInteractions(scheduler);
    }

    @Test
    void offThreadChunkLoadIsDeferredToTheMainThread() {
        when(server.isPrimaryThread()).thenReturn(false);
        when(player.isOnline()).thenReturn(true);

        listener.onPlayerChunkLoad(load());

        verify(previews, never())
                .playerChunkLoaded(
                        any(), any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
        scheduled().run();
        verify(previews).playerChunkLoaded(player, world, 3, -4);
    }

    @Test
    void offThreadChunkUnloadIsDeferredToTheMainThread() {
        when(server.isPrimaryThread()).thenReturn(false);
        when(player.isOnline()).thenReturn(true);

        listener.onPlayerChunkUnload(unload());

        scheduled().run();
        verify(previews).playerChunkUnloaded(player, world, 3, -4);
    }

    @Test
    void deferredEventForAPlayerWhoQuitIsDropped() {
        when(server.isPrimaryThread()).thenReturn(false);
        when(player.isOnline()).thenReturn(false);

        listener.onPlayerChunkLoad(load());

        scheduled().run();
        verifyNoInteractions(previews);
    }

    @Test
    void offThreadEventAfterDisableIsIgnored() {
        when(server.isPrimaryThread()).thenReturn(false);
        when(plugin.isEnabled()).thenReturn(false);

        listener.onPlayerChunkLoad(load());

        verifyNoInteractions(scheduler);
        verifyNoInteractions(previews);
    }

    @Test
    void aLoadedChunkRendersItsPreviewsAndIsQueuedForShopDiscovery() {
        listener.onChunkLoad(new org.bukkit.event.world.ChunkLoadEvent(chunk, false));

        verify(previews).loadChunk("shops", 3, -4);
        verify(resync).discoverChunk(chunk);
    }

    @Test
    void anUnloadedChunkDropsItsPreviewsAndLeavesTheDiscoveryQueue() {
        listener.onChunkUnload(new org.bukkit.event.world.ChunkUnloadEvent(chunk, false));

        verify(previews).destroyChunk("shops", 3, -4);
        verify(resync).forgetChunk(chunk);
        verify(resync, never()).discoverChunk(any());
    }

    @Test
    void leavingAWorldForgetsThePreviewsHeldInTheWorldTheyLeft() {
        World from = mock(World.class);

        listener.onChangedWorld(new org.bukkit.event.player.PlayerChangedWorldEvent(player, from));

        verify(previews).playerLeftWorld(player, from);
    }

    @Test
    void aRespawnRetracksThePlayerAndAQuitForgetsThem() {
        listener.onRespawn(new org.bukkit.event.player.PlayerRespawnEvent(
                player, new org.bukkit.Location(world, 0, 64, 0), false));
        verify(previews).playerRespawned(player);
        verify(previews, never()).playerQuit(any());

        listener.onQuit(new org.bukkit.event.player.PlayerQuitEvent(
                player,
                net.kyori.adventure.text.Component.empty(),
                org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED));
        verify(previews).playerQuit(player);
    }

    private org.bukkit.event.player.PlayerJoinEvent join() {
        return new org.bukkit.event.player.PlayerJoinEvent(player, net.kyori.adventure.text.Component.empty());
    }

    private Runnable asyncJoinTask() {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskAsynchronously(eq(plugin), task.capture());
        return task.getValue();
    }

    @Test
    void aJoinerSeesPreviewsOnlyAfterTheirStoredPreferenceHasBeenReadOffTheMainThread() {
        java.util.UUID id = java.util.UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        io.paradaux.treasury.api.ShopQueryApi query = mock(io.paradaux.treasury.api.ShopQueryApi.class);
        when(market.searchEnabled()).thenReturn(true);
        when(market.shopQuery()).thenReturn(query);
        when(presentation.defaultVisible()).thenReturn(true);
        when(query.previewVisible(id, true)).thenReturn(false);

        listener.onJoin(join());

        verifyNoInteractions(query); // nothing is read on the joining (main) thread
        verifyNoInteractions(previews);
        asyncJoinTask().run();
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(market, query);
        order.verify(market).awaitWrites(); // a toggle just written must be visible to the read
        order.verify(query).previewVisible(id, true);
        verifyNoInteractions(previews); // applying touches live entities: back on the main thread
        scheduled().run();
        verify(previews).applyPreference(player, false);
    }

    @Test
    void aPlayerWhoLeftBeforeThePreferenceArrivedIsNotApplied() {
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        when(player.isOnline()).thenReturn(false);
        when(market.searchEnabled()).thenReturn(true);
        when(market.shopQuery()).thenReturn(mock(io.paradaux.treasury.api.ShopQueryApi.class));

        listener.onJoin(join());
        asyncJoinTask().run();
        scheduled().run();

        verify(previews, never()).applyPreference(any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void aFailedPreferenceReadLeavesThePlayerWithTheDefaultAndSchedulesNothing() {
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
        when(market.searchEnabled()).thenReturn(true);
        when(market.shopQuery()).thenThrow(new IllegalStateException("db down"));

        listener.onJoin(join());
        asyncJoinTask().run();

        verify(scheduler, never()).runTask(eq(plugin), any(Runnable.class));
        verifyNoInteractions(previews);
    }

    @Test
    void withoutTheSearchApiAJoinReadsNothing() {
        when(market.searchEnabled()).thenReturn(false);

        listener.onJoin(join());

        verifyNoInteractions(scheduler);
        verifyNoInteractions(previews);
    }
}
