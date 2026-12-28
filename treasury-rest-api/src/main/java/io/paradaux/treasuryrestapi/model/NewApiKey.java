package io.paradaux.treasuryrestapi.model;

import java.time.LocalDateTime;
import java.util.UUID;
import lombok.Builder;
import lombok.Data;

/** An {@code api_keys} row about to be inserted; {@code keyId} is filled in by the insert. */
@Data
@Builder
public class NewApiKey {
    private long keyId;
    private String keyType;
    private Long accountId;
    private Long firmId;
    private UUID owner;
    private String jwtId;
    private LocalDateTime issuedAt;
    private LocalDateTime expiresAt;
}
