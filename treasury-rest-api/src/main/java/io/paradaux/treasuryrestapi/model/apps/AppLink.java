package io.paradaux.treasuryrestapi.model.apps;

import lombok.Data;

@Data
public class AppLink {
    private long linkId;
    private long appId;
    private String customerRef;
}
