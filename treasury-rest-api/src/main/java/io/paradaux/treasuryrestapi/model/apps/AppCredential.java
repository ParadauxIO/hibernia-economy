package io.paradaux.treasuryrestapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

@Data
public class AppCredential {
    private long credentialId;
    private long appId;
    private byte[] secretHash;
    private boolean revoked;
    private String appStatus;
}
