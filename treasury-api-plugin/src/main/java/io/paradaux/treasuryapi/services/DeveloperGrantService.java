package io.paradaux.treasuryapi.services;

import io.paradaux.treasuryapi.model.apps.Decision;
import io.paradaux.treasuryapi.model.apps.PendingGrant;
import io.paradaux.treasuryapi.model.apps.WaitingGrant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** In-game side of developer app grants (wiki/developer-apps.md). Every method blocks on the database. */
public interface DeveloperGrantService {

    /** The availability gate: the {@code treasury.developer_apps} flag, or a stored {@code apps.preview}. */
    boolean available(UUID player);

    /** The players among these the feature is open to, in at most two queries however many there are. */
    Set<UUID> availableAmong(Set<UUID> players);

    /** The player's grants that can still be confirmed; empty when the feature is not open to them. */
    List<PendingGrant> pending(UUID player);

    /**
     * Every grant waiting on anyone. Only call when the gate has passed for at least one
     * player: it queries tables that exist from V79.
     */
    List<WaitingGrant> waiting();

    Decision confirm(UUID player, String grantId);

    Decision decline(UUID player, String grantId);
}
