package io.paradaux.treasuryapi.model.apps;

import java.util.UUID;
import lombok.Data;

/** The id of a grant still waiting on its approver. */
@Data
public class WaitingGrant {
    private UUID approverUuid;
    private String publicId;
}
