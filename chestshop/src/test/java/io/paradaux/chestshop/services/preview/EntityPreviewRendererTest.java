package io.paradaux.chestshop.services.preview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.function.Consumer;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

/** The real-entity fallback used when PacketEvents is absent. */
class EntityPreviewRendererTest {

    private JavaPlugin plugin;
    private World world;
    private ItemDisplay display;
    private EntityPreviewRenderer renderer;
    private ItemStack diamond;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        MockBukkit.mock();
        diamond = new ItemStack(Material.DIAMOND);
        plugin = mock(JavaPlugin.class);
        Server server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        world = mock(World.class);
        display = mock(ItemDisplay.class);
        when(display.isValid()).thenReturn(true);
        when(display.getTransformation())
                .thenReturn(new Transformation(new Vector3f(), new Quaternionf(), new Vector3f(1), new Quaternionf()));
        when(world.spawn(any(Location.class), eq(ItemDisplay.class), any(Consumer.class)))
                .thenAnswer(inv -> {
                    Consumer<ItemDisplay> configure = inv.getArgument(2);
                    configure.accept(display);
                    return display;
                });
        renderer = new EntityPreviewRenderer(plugin);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void foreignHandlesAreIgnoredAndRealOnesAreAlwaysObserved() {
        PreviewRenderer.Handle foreign = new PreviewRenderer.Handle() {};
        assertThat(renderer.isValid(foreign)).isFalse();
        renderer.hide(foreign);
        renderer.resize(foreign, 1f);

        PreviewRenderer.Handle handle = renderer.show(null, world, 1, 64, 1, diamond, "n", 0.5f);
        assertThat(renderer.isValid(handle)).isTrue();
        assertThat(renderer.isObserved(handle)).isTrue();
    }

    @Test
    void resizeRewritesTheScaleOfTheLiveDisplay() {
        PreviewRenderer.Handle handle = renderer.show(null, world, 1, 64, 1, diamond, "n", 0.5f);
        renderer.resize(handle, 0.9f);
        var captured = org.mockito.ArgumentCaptor.forClass(Transformation.class);
        verify(display, org.mockito.Mockito.atLeast(2)).setTransformation(captured.capture());
        assertThat(captured.getValue().getScale()).isEqualTo(new Vector3f(0.9f));
    }

    @Test
    void hiddenPlayersAreOfflineOrOnlineWhenADisplayIsSpawned() {
        Player online = mock(Player.class);
        Player offline = mock(Player.class);
        UUID offlineId = UUID.randomUUID();
        when(online.getUniqueId()).thenReturn(UUID.randomUUID());
        when(offline.getUniqueId()).thenReturn(offlineId);
        when(plugin.getServer().getPlayer(online.getUniqueId())).thenReturn(online);
        renderer.applyPreference(online, false);
        renderer.applyPreference(offline, false);

        PreviewRenderer.Handle handle = renderer.show(null, world, 1, 64, 1, diamond, "n", 0.5f);
        verify(online).hideEntity(plugin, display);

        renderer.applyPreference(online, true);
        verify(online).showEntity(plugin, display);
        renderer.hide(handle);
        verify(display).remove();
    }
}
