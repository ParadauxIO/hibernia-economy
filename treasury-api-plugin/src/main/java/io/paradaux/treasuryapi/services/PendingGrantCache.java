package io.paradaux.treasuryapi.services;

import com.google.inject.Singleton;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each online player's pending grant ids, for tab completion, which must not query the
 * database. It may be stale: confirming and declining always re-check.
 */
@Singleton
public class PendingGrantCache {

    private final Map<UUID, List<String>> byPlayer = new ConcurrentHashMap<>();

    public List<String> get(UUID player) {
        return byPlayer.getOrDefault(player, List.of());
    }

    public void put(UUID player, List<String> grantIds) {
        byPlayer.put(player, List.copyOf(grantIds));
    }

    public void forget(UUID player, String grantId) {
        byPlayer.computeIfPresent(
                player,
                (id, grants) -> grants.stream().filter(g -> !g.equals(grantId)).toList());
    }

    public void remove(UUID player) {
        byPlayer.remove(player);
    }
}
