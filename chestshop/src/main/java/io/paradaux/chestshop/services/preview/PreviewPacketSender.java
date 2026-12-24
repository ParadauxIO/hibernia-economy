package io.paradaux.chestshop.services.preview;

import org.bukkit.entity.Player;

/**
 * The wire side of {@link PacketPreviewRenderer}: turns previews into spawn / metadata / destroy
 * packets for one viewer. The only implementation that touches PacketEvents is
 * {@code PacketEventsPreviewSender}; tests use a recording fake.
 *
 * <p>Implementations may be called from any thread's point of view but are in practice called on the
 * main thread; they must not touch registry state.
 */
public interface PreviewPacketSender {

    /** Spawn the preview's entity for {@code viewer} and send its full metadata. */
    void spawn(Player viewer, PacketPreview preview);

    /** Re-send the preview's full metadata (item, name or scale changed). */
    void update(Player viewer, PacketPreview preview);

    /** Remove the entities with these ids from {@code viewer}'s client. */
    void destroy(Player viewer, int[] entityIds);

    default void forget(Player viewer) {}

    default void flush() {}
}
