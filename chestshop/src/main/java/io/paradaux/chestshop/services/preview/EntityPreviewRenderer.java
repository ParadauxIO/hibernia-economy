package io.paradaux.chestshop.services.preview;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Transformation;
import org.joml.Vector3f;

/**
 * Fallback renderer used when PacketEvents is absent: one real, non-persistent {@link ItemDisplay}
 * per preview. Per-player visibility is honoured with {@code hideEntity}.
 */
public final class EntityPreviewRenderer implements PreviewRenderer {

    private record EntityHandle(ItemDisplay display) implements Handle {}

    private final JavaPlugin plugin;
    private final Set<ItemDisplay> displays = ConcurrentHashMap.newKeySet();
    // players who have previews turned off (hidden for them only)
    private final Set<UUID> previewHidden = ConcurrentHashMap.newKeySet();

    public EntityPreviewRenderer(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public Handle show(Handle existing, World world, int x, int y, int z, ItemStack item, String name, float scale) {
        java.util.function.Consumer<ItemDisplay> configure = d -> {
            d.setItemStack(item);
            d.customName(net.kyori.adventure.text.Component.text(name));
            d.setCustomNameVisible(!name.isEmpty());
            d.setBillboard(Display.Billboard.CENTER);
            d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.GROUND);
            Transformation tr = d.getTransformation();
            d.setTransformation(new Transformation(
                    tr.getTranslation(), tr.getLeftRotation(), new Vector3f(scale), tr.getRightRotation()));
            d.setPersistent(false);
            d.setVisibleByDefault(true);
        };
        if (existing instanceof EntityHandle handle) {
            configure.accept(handle.display());
            return handle;
        }
        ItemDisplay display = world.spawn(new Location(world, x + 0.5, y + 1, z + 0.5), ItemDisplay.class, configure);
        displays.add(display);
        // Honour players who have previews turned off.
        for (UUID id : previewHidden) {
            Player p = plugin.getServer().getPlayer(id);
            if (p != null) {
                p.hideEntity(plugin, display);
            }
        }
        return new EntityHandle(display);
    }

    @Override
    public boolean isValid(Handle handle) {
        return handle instanceof EntityHandle h && h.display().isValid();
    }

    @Override
    public boolean isObserved(Handle handle) {
        return true; // a real entity is always ticked and tracked, seen or not
    }

    @Override
    public void hide(Handle handle) {
        if (handle instanceof EntityHandle h) {
            displays.remove(h.display());
            h.display().remove();
        }
    }

    @Override
    public void resize(Handle handle, float scale) {
        if (handle instanceof EntityHandle h) {
            Transformation tr = h.display().getTransformation();
            h.display()
                    .setTransformation(new Transformation(
                            tr.getTranslation(), tr.getLeftRotation(), new Vector3f(scale), tr.getRightRotation()));
        }
    }

    @Override
    public void applyPreference(Player player, boolean visible) {
        if (visible) {
            previewHidden.remove(player.getUniqueId());
            displays.forEach(d -> player.showEntity(plugin, d));
        } else {
            previewHidden.add(player.getUniqueId());
            displays.forEach(d -> player.hideEntity(plugin, d));
        }
    }

    @Override
    public void clear() {
        displays.forEach(ItemDisplay::remove);
        displays.clear();
    }
}
