package io.paradaux.treasury.services;

import java.util.UUID;

/**
 * Short-lived "run it again to confirm" tokens for destructive admin commands
 * ({@code /eco set}, {@code /eco reset}, {@code /tax trigger}) (ADT-300). The first
 * run records exactly what was previewed; the same command run again with the
 * {@code confirm} argument within {@link #TTL_SECONDS} seconds performs it.
 */
public interface AdminConfirmationService {

    /** How long a previewed command stays confirmable. */
    long TTL_SECONDS = 30L;

    /** Record that {@code actor} has been shown what {@code action} will do. */
    void request(UUID actor, String action);

    /**
     * Consume a pending confirmation: {@code true} iff {@code actor} has an unexpired
     * preview of exactly {@code action} (which is then cleared). Any other preview the
     * actor held is cleared too, so a confirmation cannot be replayed.
     */
    boolean consume(UUID actor, String action);
}
