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
        listener = new PreviewListener(
                plugin,
                previews,
                mock(MarketService.class),
                mock(FindPresentation.class),
                mock(MarketResyncService.class));
        player = mock(Player.class);
        world = mock(World.class);
        chunk = mock(Chunk.class);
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
}
