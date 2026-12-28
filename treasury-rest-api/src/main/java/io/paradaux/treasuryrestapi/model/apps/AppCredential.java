package io.paradaux.treasuryrestapi.model.apps;

import lombok.Data;

@Data
public class AppCredential {
    private long credentialId;
    private long appId;
    private byte[] secretHash;
    private boolean revoked;
    private String appStatus;
}
