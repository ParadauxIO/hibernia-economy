package io.paradaux.chestshop.services.preview;

import java.util.UUID;
import org.bukkit.inventory.ItemStack;

/**
 * One client-side-only preview: the entity id/UUID the clients are told about and what it shows.
 * Plain data, no PacketEvents types, so it can cross the {@link PreviewPacketSender} seam. Main thread only.
 */
public final class PacketPreview implements PreviewRenderer.Handle {

    private final int entityId;
    private final UUID uuid;
    private final UUID worldId;
    private final int x;
    private final int y;
    private final int z;
    private ItemStack item;
    private String name;
    private float scale;

    PacketPreview(
            int entityId, UUID uuid, UUID worldId, int x, int y, int z, ItemStack item, String name, float scale) {
        this.entityId = entityId;
        this.uuid = uuid;
        this.worldId = worldId;
        this.x = x;
        this.y = y;
        this.z = z;
        this.item = item;
        this.name = name;
        this.scale = scale;
    }

    public int entityId() {
        return entityId;
    }

    public UUID uuid() {
        return uuid;
    }

    public UUID worldId() {
        return worldId;
    }

    /** Sign block x; the preview floats one block above it. */
    public int x() {
        return x;
    }

    public int y() {
        return y;
    }

    public int z() {
        return z;
    }

    public ItemStack item() {
        return item;
    }

    public String name() {
        return name;
    }

    public float scale() {
        return scale;
    }

    void update(ItemStack item, String name, float scale) {
        this.item = item;
        this.name = name;
        this.scale = scale;
    }

    void rescale(float scale) {
        this.scale = scale;
    }
}
