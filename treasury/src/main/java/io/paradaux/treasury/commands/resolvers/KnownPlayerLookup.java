package io.paradaux.treasury.commands.resolvers;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.treasury.services.PlayerDirectoryService;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

/**
 * The one lookup commands use to turn a typed player name into a player the economy
 * knows: the server's usercache first, then the economy's player directory, so a name
 * that has aged out of the usercache (or a Bedrock name that was never cached) still
 * resolves (PAR-150, ADT-252).
 *
 * <p>The directory read is a database query. Call this only from an {@code @Async}
 * command handler or another off-main-thread context.
 */
@Singleton
public class KnownPlayerLookup {

    private final PlayerDirectoryService playerDirectory;

    @Inject
    public KnownPlayerLookup(PlayerDirectoryService playerDirectory) {
        this.playerDirectory = playerDirectory;
    }

    /** The known player for a typed name, or {@code null} if neither source knows it. */
    public KnownPlayer find(PlayerName typed) {
        return typed == null ? null : find(typed.value());
    }

    public KnownPlayer find(String name) {
        if (name == null || name.isBlank()) return null;
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null && (cached.hasPlayedBefore() || cached.isOnline())) {
            return new KnownPlayer(cached.getUniqueId(), cached.getName() != null ? cached.getName() : name);
        }
        Optional<UUID> resolved = playerDirectory.resolveUuidByName(name);
        if (resolved.isEmpty()) return null;
        UUID uuid = resolved.get();
        return new KnownPlayer(uuid, playerDirectory.resolveNameByUuid(uuid).orElse(name));
    }
}
