package io.paradaux.chestshop.services;

import io.paradaux.treasury.api.market.ShopResult;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Floating item previews above shop signs — a port of the legacy chestshop-database
 * holograms. One preview per shop, a block above the sign, indexed by chunk so the
 * {@code PreviewListener} can load/unload them with the chunk. Previews are client-side packet
 * entities when PacketEvents is installed (tracked per player via {@link #playerChunkLoaded}
 * and friends), real non-persistent {@code ItemDisplay} entities otherwise. A player who turns
 * previews off sees none of them.
 */
public interface PreviewService {
    String cleanupSummary();

    /** Queue a registry shop for asynchronous decoding and rendering (no-op if its hologram flag is off). */
    void render(ShopResult shop);

    /** Render (or replace) the hologram for a shop at a sign location. Main thread. */
    void render(String worldName, int x, int y, int z, ItemStack item);

    /** Remove the hologram at a sign location, if any. */
    void destroy(String worldName, int x, int y, int z);

    /** Remove every hologram in a chunk (chunk unload). */
    void destroyChunk(String worldName, int chunkX, int chunkZ);

    /** Remove every tracked hologram (plugin disable — the displays would otherwise outlive it). */
    void destroyAll();

    /**
     * Look a chunk's shops up in the registry and render the holograms it is missing
     * (chunk load / resync). The lookup is asynchronous. Main thread.
     */
    void loadChunk(String worldName, int chunkX, int chunkZ);

    /** {@link #loadChunk} for every chunk already loaded (plugin enable). Main thread. */
    void loadAll();

    /**
     * Re-read one shop from the registry and replace its hologram — or drop it if the shop
     * is gone or has its hologram off (shop created / re-registered). Main thread.
     */
    void refresh(String worldName, int x, int y, int z);

    /** Apply the configured scale to existing displays. Main thread. */
    void resize();

    /** Set whether a player sees previews, updating live displays (does not persist). */
    void applyPreference(Player player, boolean visible);

    /** The server sent a chunk to a player: show them the previews in it. Main thread. */
    void playerChunkLoaded(Player player, World world, int chunkX, int chunkZ);

    /** The server told a player to forget a chunk: forget its previews for them. Main thread. */
    void playerChunkUnloaded(Player player, World world, int chunkX, int chunkZ);

    /** A player left a world: forget the chunks they held there. Main thread. */
    void playerLeftWorld(Player player, World world);

    /** A player respawned: their client dropped its entities, and the chunks will be sent again. Main thread. */
    void playerRespawned(Player player);

    /** A player quit: forget everything tracked for them. Main thread. */
    void playerQuit(Player player);
}
