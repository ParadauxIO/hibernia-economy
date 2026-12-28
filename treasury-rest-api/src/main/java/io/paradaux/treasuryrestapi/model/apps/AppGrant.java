package io.paradaux.treasuryrestapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

@Data
public class AppGrant {
    private long grantId;
    private String publicId;
    private long appId;
    private long accountId;
    private Long firmId;
    private UUID approverUuid;
    private String permissions;
    private BigDecimal paymentLimit;
    private BigDecimal dailyLimit;
    private String status;
    private String customerRef;
    private LocalDateTime expiresAt;
    private boolean expired;
    private String accountName;
    private String playerName;
}
