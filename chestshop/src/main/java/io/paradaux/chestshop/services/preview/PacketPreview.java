package io.paradaux.chestshop.services.preview;

import java.util.UUID;
import java.util.function.Function;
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
    // Wire-format form of {@link #item}, built lazily by the sender and shared by every viewer (PAR-613).
    // Opaque here so PacketEvents types stay in the sender. Main thread only, like the rest of this class.
    private Object wireItem;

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

    /**
     * The sender's converted form of {@link #item()}: {@code converter} runs once per item reference and
     * the result is reused for every viewer until {@link #update} swaps the item.
     */
    @SuppressWarnings("unchecked")
    <T> T wireItem(Function<ItemStack, T> converter) {
        if (wireItem == null) {
            wireItem = converter.apply(item);
        }
        return (T) wireItem;
    }

    void update(ItemStack item, String name, float scale) {
        if (item != this.item) {
            this.wireItem = null;
        }
        this.item = item;
        this.name = name;
        this.scale = scale;
    }

    void rescale(float scale) {
        this.scale = scale;
    }
}
