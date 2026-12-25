package io.paradaux.business.internal.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A firm whose name a player took (PAR-501), as the displaced-firm sweep and the proprietor notice read it.
 * Which fields are set depends on the query that produced it.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class DisplacedFirm {
    private int firmId;
    /** The firm's current name. */
    private String displayName;

    private boolean archived;
    private boolean nameReleased;
    /** The player who took the name. */
    private String playerUuid;

    /** The name the player took, as the player spells it. */
    private String playerName;
    /** The name as the displacement event recorded it: the firm's name at the time, in the player's spelling. */
    private String eventName;
}
