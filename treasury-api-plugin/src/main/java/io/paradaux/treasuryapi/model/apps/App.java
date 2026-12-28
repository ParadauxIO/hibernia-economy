package io.paradaux.treasuryapi.model.apps;

import java.util.UUID;
import lombok.Data;

/** What the confirmation checks need to know about an app. */
@Data
public class App {
    private String publicId;
    private Integer ownerFirmId;
    private UUID responsibleUuid;
    private String status;
    private Long liveVersionId;
    /** The live version's name, or the newest version's before the first approval. */
    private String name;
}
