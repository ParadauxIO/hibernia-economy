package io.paradaux.treasury.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.common.flags.NameNamespaceFlags;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.mappers.EconomyPlayerMapper;
import io.paradaux.treasury.services.PlayerDirectoryService;
import java.util.Optional;
import java.util.UUID;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class PlayerDirectoryServiceImpl implements PlayerDirectoryService {

    private final EconomyPlayerMapper economyPlayers;
    private final FeatureFlagApi flags;

    /**
     * A fixed pool of stripe locks that serialise concurrent {@link #recordLogin}
     * calls for the same UUID within this JVM. A previous version keyed a
     * {@code ConcurrentHashMap<UUID,Object>} which grew without bound (one entry per
     * player ever seen); striping by hash gives the same intra-process serialisation
     * with fixed memory. Cross-process correctness comes from the {@code FOR UPDATE}
     * row lock below, not these monitors (ADT-9).
     */
    private static final int LOGIN_LOCK_STRIPES = 64;

    private final Object[] loginLocks;

    @Inject
    public PlayerDirectoryServiceImpl(EconomyPlayerMapper economyPlayers, FeatureFlagApi flags) {
        this.economyPlayers = economyPlayers;
        this.flags = flags;
        Object[] locks = new Object[LOGIN_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        this.loginLocks = locks;
    }

    @Override
    @Transactional
    public Long recordLogin(UUID playerUuid, String currentName, long epochSeconds) {
        Object lock = loginLocks[Math.floorMod(playerUuid.hashCode(), LOGIN_LOCK_STRIPES)];
        synchronized (lock) {
            // Create/lock only this UUID before reading its login clock. The
            // placeholder and update share this transaction, so a name conflict
            // rolls back a newly created row as well.
            economyPlayers.ensurePlayer(playerUuid);

            // Capture the previous login before overwriting it; the caller prorates
            // against this so it must be read and replaced as one atomic step. The
            // FOR UPDATE row lock serialises this across processes on a multi-writer
            // DB — the JVM monitor above only covers concurrent logins in this JVM.
            Long previousEpoch = economyPlayers.findLastLoginForUpdate(playerUuid);

            // The per-player name index rejects conflicts without updating the
            // other identity's row or tax-proration epoch. While the name namespace
            // is enforced, a legacy account linked to the government account of the
            // same name does not take that name; the flag read is a cached snapshot.
            if (NameNamespaceFlags.isEnforcing(flags::isEnabled)) {
                economyPlayers.updateLoginLeavingALinkedGovernmentName(playerUuid, currentName, epochSeconds);
            } else {
                economyPlayers.updateLogin(playerUuid, currentName, epochSeconds);
            }

            return previousEpoch;
        }
    }

    @Override
    @Transactional
    public Optional<UUID> resolveUuidByName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(economyPlayers.findUuidByName(name.trim()));
    }

    @Override
    @Transactional
    public Optional<String> resolveNameByUuid(UUID playerUuid) {
        return Optional.ofNullable(economyPlayers.findNameByUuid(playerUuid));
    }
}
