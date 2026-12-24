package io.paradaux.business.services;

import io.paradaux.business.internal.model.DisplacedFirm;
import java.util.List;
import java.util.UUID;

/**
 * Handles firms whose name a player has taken while the name namespace is enforced (PAR-501). Both
 * methods do nothing, and ask the database nothing, unless both name flags are on.
 */
public interface DisplacedFirmService {

    /** The message every displaced firm's online members and, later, its proprietor receive. */
    String RENAMED_MESSAGE_KEY = "business.firm.name.displaced";

    /**
     * One pass: renames displaced active firms, releases the names of completely disbanded ones, and
     * brings the corporate account labels of renamed firms in line. Idempotent. A failure on one firm
     * is logged and the pass carries on; only a failure to load the worklist is thrown.
     */
    void sweep();

    /**
     * The proprietor's active firms that a player displaced in the last 7 days and whose name has
     * changed since, one entry per firm. Empty while not enforcing.
     */
    List<DisplacedFirm> renamedFirmsOf(UUID proprietor);
}
