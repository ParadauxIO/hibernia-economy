package io.paradaux.chestshop.services.preview;

import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * How a shop preview (the floating item above a sign) reaches players. The registry, the async
 * lookups and the validation sweep live in {@code PreviewServiceImpl}; a renderer only knows how
 * to make one preview visible, change it and take it away.
 *
 * <p>Two implementations: {@link PacketPreviewRenderer} sends client-side-only entities through
 * PacketEvents (no server entity at all), and {@link EntityPreviewRenderer} spawns a real
 * non-persistent {@code ItemDisplay} and is the fallback when PacketEvents is absent.
 *
 * <p>Threading: every method is called on the server main thread.
 */
public interface PreviewRenderer {

    /** Opaque per-preview state owned by the renderer that created it. */
    interface Handle {}

    /**
     * Create the preview, or update {@code existing} (a handle this renderer returned earlier) in
     * place, and return the handle to keep. The preview sits one block above the sign.
     */
    Handle show(Handle existing, World world, int x, int y, int z, ItemStack item, String name, float scale);

    /** Whether {@code handle} is still usable ({@code false} if its backing entity was removed externally). */
    boolean isValid(Handle handle);

    /** Whether anyone can currently see {@code handle}; the validation sweep skips unseen previews. */
    boolean isObserved(Handle handle);

    /** Take the preview away from everyone who sees it. */
    void hide(Handle handle);

    /** Apply a new scale to an existing preview. */
    void resize(Handle handle, float scale);

    /** Turn previews on or off for one player. */
    void applyPreference(Player player, boolean visible);

    /** Remove every preview this renderer has made (plugin disable). */
    void clear();

    // ---- per-player chunk tracking: only meaningful to packet renderers --------------------------------------

    /** The server sent this chunk to {@code player}. */
    default void chunkSent(Player player, World world, int chunkX, int chunkZ) {}

    /** The server told {@code player} to forget this chunk. */
    default void chunkForgotten(Player player, World world, int chunkX, int chunkZ) {}

    /** {@code player} left {@code world} (world change); drop everything tracked for it there. */
    default void worldLeft(Player player, World world) {}

    /** Drop the chunks tracked for {@code player} (respawn resends them); its preference is kept. */
    default void forgetPlayer(Player player) {}

    /** {@code player} quit: drop its chunks and its preference. */
    default void playerQuit(Player player) {}

    /** Learn which chunks an already-online player has been sent (plugin enabled on a running server). */
    default void seedPlayer(Player player) {}
}
