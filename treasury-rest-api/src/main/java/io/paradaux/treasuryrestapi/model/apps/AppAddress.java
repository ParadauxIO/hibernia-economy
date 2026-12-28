package io.paradaux.treasuryrestapi.model.apps;

import lombok.Data;

@Data
public class AppAddress {
    private long addressId;
    private long appId;
    private String cidr;
}
