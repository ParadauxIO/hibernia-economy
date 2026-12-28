package io.paradaux.treasuryrestapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

@Data
public class AppWebhook {
    private long appId;
    private String targetUrl;
    private String secret;
    private boolean active;
}
