package io.paradaux.treasuryrestapi.model.apps;

import lombok.Data;

@Data
public class AppWebhook {
    private long appId;
    private String targetUrl;
    private String secret;
    private boolean active;
}
