package io.paradaux.treasury.services.cache;

import com.google.inject.Singleton;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Caches {@code UUID -> PERSONAL account_id}. Accounts are archived, never deleted,
 * but an administrator can change an account's owner outside this plugin, so a hit is
 * only a hint: callers confirm the current owner before using it and call
 * {@link #invalidate} on a mismatch. Only positive resolutions are cached — a missing key means
 * "not resolved yet", never "no account", so we never cache a negative.
 *
 * <p>Eliminates the {@code findPersonalAccountId} + {@code findById} round-trips on
 * the hot Vault deposit/withdraw and balance-check paths for already-seen players.
 */
@Singleton
public class PersonalAccountCache {

    private final ConcurrentMap<UUID, Integer> cache = new ConcurrentHashMap<>();

    /** Cached account id for the owner, or {@code null} if not resolved yet. */
    public Integer get(UUID ownerUuid) {
        return cache.get(ownerUuid);
    }

    public void put(UUID ownerUuid, int accountId) {
        cache.put(ownerUuid, accountId);
    }

    /** Drops a single entry (e.g. if an account is ever archived/recreated). */
    public void invalidate(UUID ownerUuid) {
        cache.remove(ownerUuid);
    }
}
