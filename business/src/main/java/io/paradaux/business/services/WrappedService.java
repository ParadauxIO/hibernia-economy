package io.paradaux.business.services;

import io.paradaux.business.internal.model.wrapped.WrappedEdition;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The firm year-end Wrapped recap (PAR-657). Every method checks the {@value #FLAG} release flag
 * first and returns nothing, without touching the database, while it is off.
 *
 * <p>A reader is a firm's proprietor or one of its current employees. Anyone else gets what a
 * reader of a firm with no recap gets, so the answer never says whether a firm has one.
 */
public interface WrappedService {

    /** The release flag that switches Wrapped on. */
    String FLAG = "business.wrapped";

    /** A firm's usable recap for the current edition. */
    record FirmWrapped(int firmId, String firmName, WrappedEdition edition) {}

    /**
     * The player's recap for the firm, marking it as opened by them if this is the first time.
     * Empty when the flag is off, the player is not part of the firm, the firm has no row for the
     * current edition, or the row is not a recap this version understands. That last case is
     * logged once for each firm while the server is up, naming the firm and edition and never
     * the stored text.
     */
    Optional<FirmWrapped> open(UUID playerUuid, int firmId);

    /** The firms whose current-edition recap the player can open, by firm name. Opens nothing. */
    List<FirmWrapped> available(UUID playerUuid);

    /**
     * The recaps to remind the player about: they belong to the firm, have not opened the recap
     * and it was built within the last 14 days. Empty otherwise, including while the flag is off.
     */
    List<FirmWrapped> pendingReminders(UUID playerUuid);
}
