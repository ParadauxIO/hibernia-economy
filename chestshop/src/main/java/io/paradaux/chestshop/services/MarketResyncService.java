package io.paradaux.chestshop.services;

import org.bukkit.command.CommandSender;

/**
 * Rebuilds the live shop registry by scanning the world: for each scanned chunk
 * it upserts every valid ChestShop sign (discovery + stock/capacity refresh) and
 * deactivates any previously-registered shop in that chunk whose sign is gone.
 * The {@code /find resync} maintenance command drives it (PAR-169/174).
 *
 * <p>Only loaded chunks are scanned. The command visits at most {@code chunksPerTick} chunks
 * per tick and shares a sign-check limit with background discovery. Dense chunks can take
 * several ticks. Chunk access runs on the main thread and registry lookups run off it.
 */
public interface MarketResyncService {

    /**
     * Kick off a resync, reporting progress to {@code initiator}. One at a time.
     * {@code chunksPerTick} is clamped to a sane range — the scan runs on the main thread.
     */
    void resync(CommandSender initiator, int chunksPerTick);

    /** Queue a loaded chunk for bounded discovery and reconciliation without loading any chunks. */
    void discoverChunk(org.bukkit.Chunk chunk);

    /**
     * Discard queued and partially scanned work when a chunk unloads. The next load queues
     * a fresh scan. Main thread only, like {@link #discoverChunk}.
     */
    void forgetChunk(org.bukkit.Chunk chunk);

    /** Queue chunks already loaded when ChestShop enables. */
    void discoverLoadedChunks();
}
