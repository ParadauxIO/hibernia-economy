package io.paradaux.chestshop.services.preview;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.ToIntFunction;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Renders previews as client-side-only item display entities: nothing is spawned on the server, so
 * the previews cost no per-tick activation, entity tracking or chunk entity bookkeeping. Which
 * clients see a preview is tracked per player from Paper's chunk-sent / chunk-forgotten events: a
 * preview is spawned for a player when its chunk is sent to them (or when the preview appears while
 * they already hold the chunk) and destroyed when the chunk is forgotten or the preview goes away.
 *
 * <p>Entity ids come from the server's own counter ({@code UnsafeValues#nextEntityId}), which hands
 * out ids that can never collide with a real entity. Each preview gets a random UUID.
 *
 * <p>Threading contract: all registry state here ({@code previews}, {@code viewers}, {@code hidden})
 * is main-thread only, like the service that owns it; the {@link PreviewPacketSender} only formats and
 * writes packets and never touches this state.
 */
public final class PacketPreviewRenderer implements PreviewRenderer {

    /** Destroy packets are split so a very full chunk never produces one enormous packet. */
    private static final int DESTROY_BATCH = 256;

    private record ChunkKey(UUID worldId, int x, int z) {}

    private final PreviewPacketSender sender;
    private final ToIntFunction<World> entityIds;

    private final Map<ChunkKey, Set<PacketPreview>> previews = new HashMap<>();
    // players holding each chunk, whether or not they have previews turned on
    private final Map<ChunkKey, Set<Player>> viewers = new HashMap<>();
    private final Map<UUID, Set<ChunkKey>> chunksByPlayer = new HashMap<>();
    private final Set<UUID> hidden = new HashSet<>();

    public PacketPreviewRenderer(PreviewPacketSender sender, ToIntFunction<World> entityIds) {
        this.sender = sender;
        this.entityIds = entityIds;
    }

    private static ChunkKey chunkOf(PacketPreview p) {
        return new ChunkKey(p.worldId(), p.x() >> 4, p.z() >> 4);
    }

    @Override
    public Handle show(Handle existing, World world, int x, int y, int z, ItemStack item, String name, float scale) {
        PacketPreview preview;
        if (existing instanceof PacketPreview p) {
            preview = p;
            preview.update(item, name, scale);
            forEachSeeing(preview, viewer -> sender.update(viewer, preview));
        } else {
            preview = new PacketPreview(
                    entityIds.applyAsInt(world), UUID.randomUUID(), world.getUID(), x, y, z, item, name, scale);
            previews.computeIfAbsent(chunkOf(preview), k -> new LinkedHashSet<>())
                    .add(preview);
            forEachSeeing(preview, viewer -> sender.spawn(viewer, preview));
        }
        return preview;
    }

    @Override
    public boolean isValid(Handle handle) {
        return handle instanceof PacketPreview;
    }

    @Override
    public boolean isObserved(Handle handle) {
        return handle instanceof PacketPreview p
                && !viewers.getOrDefault(chunkOf(p), Set.of()).isEmpty();
    }

    @Override
    public void hide(Handle handle) {
        if (!(handle instanceof PacketPreview preview)) return;
        ChunkKey key = chunkOf(preview);
        Set<PacketPreview> inChunk = previews.get(key);
        if (inChunk == null || !inChunk.remove(preview)) return;
        if (inChunk.isEmpty()) previews.remove(key);
        int[] ids = {preview.entityId()};
        for (Player viewer : viewers.getOrDefault(key, Set.of())) {
            if (!hidden.contains(viewer.getUniqueId())) sender.destroy(viewer, ids);
        }
    }

    @Override
    public void resize(Handle handle, float scale) {
        if (handle instanceof PacketPreview preview) {
            preview.rescale(scale);
            forEachSeeing(preview, viewer -> sender.update(viewer, preview));
        }
    }

    @Override
    public void applyPreference(Player player, boolean visible) {
        UUID id = player.getUniqueId();
        if (visible) {
            if (!hidden.remove(id)) return;
            for (ChunkKey key : chunksByPlayer.getOrDefault(id, Set.of())) {
                spawnChunkFor(player, key);
            }
        } else {
            if (!hidden.add(id)) return;
            for (ChunkKey key : chunksByPlayer.getOrDefault(id, Set.of())) {
                destroyChunkFor(player, key);
            }
        }
    }

    @Override
    public void clear() {
        for (Map.Entry<ChunkKey, Set<PacketPreview>> entry : previews.entrySet()) {
            for (Player viewer : viewers.getOrDefault(entry.getKey(), Set.of())) {
                if (!hidden.contains(viewer.getUniqueId())) destroyIds(viewer, entry.getValue());
            }
        }
        sender.flush();
        previews.clear();
        viewers.clear();
        chunksByPlayer.clear();
        hidden.clear();
    }

    @Override
    public void chunkSent(Player player, World world, int chunkX, int chunkZ) {
        ChunkKey key = new ChunkKey(world.getUID(), chunkX, chunkZ);
        viewers.computeIfAbsent(key, k -> new HashSet<>()).add(player);
        chunksByPlayer
                .computeIfAbsent(player.getUniqueId(), k -> new HashSet<>())
                .add(key);
        if (!hidden.contains(player.getUniqueId())) spawnChunkFor(player, key);
    }

    @Override
    public void chunkForgotten(Player player, World world, int chunkX, int chunkZ) {
        ChunkKey key = new ChunkKey(world.getUID(), chunkX, chunkZ);
        if (!untrack(player, key)) return;
        if (!hidden.contains(player.getUniqueId())) destroyChunkFor(player, key);
    }

    @Override
    public void worldLeft(Player player, World world) {
        sender.forget(player);
        // The client discards its entities on a dimension change, so there is nothing to destroy.
        Set<ChunkKey> held = chunksByPlayer.get(player.getUniqueId());
        if (held == null) return;
        for (ChunkKey key : new ArrayList<>(held)) {
            if (key.worldId().equals(world.getUID())) untrack(player, key);
        }
    }

    @Override
    public void forgetPlayer(Player player) {
        sender.forget(player);
        Set<ChunkKey> held = chunksByPlayer.get(player.getUniqueId());
        if (held == null) return;
        for (ChunkKey key : new ArrayList<>(held)) {
            untrack(player, key);
        }
    }

    @Override
    public void playerQuit(Player player) {
        forgetPlayer(player);
        hidden.remove(player.getUniqueId());
    }

    @Override
    public void seedPlayer(Player player) {
        World world = player.getWorld();
        for (long packed : player.getSentChunkKeys()) {
            chunkSent(player, world, (int) packed, (int) (packed >> 32));
        }
    }

    /** Stop tracking {@code key} for {@code player}; whether it was tracked. */
    private boolean untrack(Player player, ChunkKey key) {
        Set<ChunkKey> held = chunksByPlayer.get(player.getUniqueId());
        if (held == null || !held.remove(key)) return false;
        if (held.isEmpty()) chunksByPlayer.remove(player.getUniqueId());
        Set<Player> seeing = viewers.get(key); // present whenever chunksByPlayer lists the chunk
        seeing.remove(player);
        if (seeing.isEmpty()) viewers.remove(key);
        return true;
    }

    private void forEachSeeing(PacketPreview preview, java.util.function.Consumer<Player> action) {
        for (Player viewer : viewers.getOrDefault(chunkOf(preview), Set.of())) {
            if (!hidden.contains(viewer.getUniqueId())) action.accept(viewer);
        }
    }

    private void spawnChunkFor(Player player, ChunkKey key) {
        for (PacketPreview preview : previews.getOrDefault(key, Set.of())) {
            sender.spawn(player, preview);
        }
    }

    private void destroyChunkFor(Player player, ChunkKey key) {
        destroyIds(player, previews.getOrDefault(key, Set.of()));
    }

    private void destroyIds(Player player, Set<PacketPreview> toDestroy) {
        if (toDestroy.isEmpty()) return;
        List<PacketPreview> all = new ArrayList<>(toDestroy);
        for (int from = 0; from < all.size(); from += DESTROY_BATCH) {
            List<PacketPreview> batch = all.subList(from, Math.min(all.size(), from + DESTROY_BATCH));
            sender.destroy(
                    player, batch.stream().mapToInt(PacketPreview::entityId).toArray());
        }
    }
}
