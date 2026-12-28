package io.paradaux.treasuryapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;

/** One pending grant as listed to its approver. {@code appName} and the other names are player-supplied. */
@Data
public class PendingGrant {
    private String publicId;
    private String appName;
    private String ownerName;
    private int accountId;
    private String accountName;
    private BigDecimal paymentLimit;
    private BigDecimal dailyLimit;
    private LocalDateTime expiresAt;
}
