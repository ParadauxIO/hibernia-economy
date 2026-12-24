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
    // The encoded metadata packet for the current item, name and scale, built lazily by the sender and
    // reused for every viewer (PAR-620). Plain bytes, so PacketEvents types stay in the sender. Never
    // written to once built; main thread only, like the rest of this class.
    private byte[] metadata;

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
     * The sender's encoded metadata packet: {@code encoder} runs once and its bytes are reused for every
     * viewer until {@link #update} or {@link #rescale} changes what the packet says. The array is shared,
     * so a caller must copy it before handing it to anything that may write to it.
     */
    byte[] metadata(Function<PacketPreview, byte[]> encoder) {
        if (metadata == null) {
            metadata = encoder.apply(this);
        }
        return metadata;
    }

    void update(ItemStack item, String name, float scale) {
        this.metadata = null;
        this.item = item;
        this.name = name;
        this.scale = scale;
    }

    void rescale(float scale) {
        this.metadata = null;
        this.scale = scale;
    }
}
