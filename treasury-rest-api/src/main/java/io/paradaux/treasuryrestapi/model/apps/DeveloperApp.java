package io.paradaux.treasuryrestapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

@Data
public class DeveloperApp {
    private long appId;
    private String publicId;
    private Long ownerFirmId;
    private UUID responsibleUuid;
    private String status;
    private String statusReason;
    private Long liveVersionId;
    private String addressExemptReason;
}
