package io.paradaux.treasury.services;

import io.paradaux.treasury.internal.model.wrapped.WrappedEdition;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * The year-end Wrapped recap (PAR-654). Both methods check the {@value #FLAG} release flag first
 * and return nothing, without touching the database, while it is off.
 */
public interface WrappedService {

    /** The release flag that switches Wrapped on. */
    String FLAG = "treasury.wrapped";

    /**
     * The player's recap for the current edition, marking it as opened if this is the first time.
     * Empty when the flag is off, the player has no row for the current edition, or the row is not
     * a recap this version understands. That case is logged once for each player while the server
     * is up, naming the player and edition and never the stored text.
     */
    Optional<WrappedEdition> open(UUID playerUuid);

    /**
     * The edition to remind the player about: they have a usable recap for the current edition that
     * they have not opened and that was built within the last 14 days. Empty otherwise, including
     * while the flag is off.
     */
    OptionalInt pendingReminder(UUID playerUuid);
}
