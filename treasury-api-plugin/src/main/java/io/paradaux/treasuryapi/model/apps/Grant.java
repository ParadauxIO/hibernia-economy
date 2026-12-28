package io.paradaux.treasuryapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

/** A {@code developer_app_grant} row, as read under its lock. Times are UTC. */
@Data
public class Grant {
    private long grantId;
    private String publicId;
    private long appId;
    private int accountId;
    private Integer firmId;
    private UUID approverUuid;
    private String permissions;
    private BigDecimal paymentLimit;
    private BigDecimal dailyLimit;
    private String status;
    private String customerRef;
    private LocalDateTime expiresAt;
    /** Younger than 24 hours and not past its own expiry. */
    private boolean open;
}
