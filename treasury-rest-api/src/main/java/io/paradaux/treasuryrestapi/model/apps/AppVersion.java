package io.paradaux.treasuryrestapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

@Data
public class AppVersion {
    private long versionId;
    private long appId;
    private String state;
    private String name;
    private String description;
    private String permissions;
    private String permissionReason;
    private String returnUrl;
    private String websiteUrl;
    private String discordUrl;
    private String sourceUrl;
    private String supportContact;
    private String discordHandle;
    private String backupContact;
    private String hostingProvider;
}
