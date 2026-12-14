package io.paradaux.business.services;

import java.util.List;
import java.util.UUID;

/**
 * In-memory index of known player names for command tab-completion (PAR-592). Prefix lookups
 * are served entirely from memory: the index is loaded and periodically refreshed from the
 * player directory on the async scheduler, and kept current between refreshes by
 * {@link #record} on join. {@link #suggest} never queries the database on the calling thread;
 * before the first load lands it only knows names recorded since startup.
 */
public interface FirmPlayerNameIndex {

    /** Up to {@code limit} distinct current names starting with {@code prefix}, most recently seen first. */
    List<String> suggest(String prefix, int limit);

    /** Note that {@code playerId} is currently called {@code name} (join, or a name change). In-memory only. */
    void record(UUID playerId, String name);
}
