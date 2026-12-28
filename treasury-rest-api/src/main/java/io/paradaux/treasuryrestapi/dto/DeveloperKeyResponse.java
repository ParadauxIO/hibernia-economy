package io.paradaux.treasuryrestapi.dto;

import java.time.Instant;

/** A newly signed key. This response is the only place the token appears. */
public record DeveloperKeyResponse(long keyId, String token, Instant expiresAt) {

    @Override
    public String toString() {
        return "DeveloperKeyResponse[keyId=" + keyId + ", expiresAt=" + expiresAt + "]";
    }
}
