package io.paradaux.treasuryrestapi.model.apps;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Data;

@Data
public class AppAddress {
    private long addressId;
    private long appId;
    private String cidr;
}
