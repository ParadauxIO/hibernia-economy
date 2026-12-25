package io.paradaux.treasury.model.economy;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * A request to move money between two accounts. {@code message} is stored in a
 * {@code VARCHAR(255)} column and {@code pluginSystem} in a {@code VARCHAR(64)} one, so
 * longer values are rejected here instead of failing inside the ledger insert.
 */
public record TransferRequest(
        int fromAccountId,
        int toAccountId,
        BigDecimal amount,
        String message,
        UUID initiator,
        @Nullable UUID authorizer,
        @Nullable String pluginSystem,
        byte @Nullable [] dedupKey) {

    /** Longest {@code message} the ledger stores. */
    public static final int MAX_MESSAGE_LENGTH = 255;

    /** Longest {@code pluginSystem} the ledger stores. */
    public static final int MAX_PLUGIN_SYSTEM_LENGTH = 64;

    public TransferRequest {
        // Validate the money-bearing fields up front so a bad request can't reach
        // the ledger (ADT-40), and defensively copy the mutable dedup key array so
        // a caller can't mutate the idempotency key after construction.
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(initiator, "initiator");
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be > 0, was " + amount);
        }
        if (message.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("message must be at most " + MAX_MESSAGE_LENGTH + " characters");
        }
        if (pluginSystem != null && pluginSystem.length() > MAX_PLUGIN_SYSTEM_LENGTH) {
            throw new IllegalArgumentException(
                    "pluginSystem must be at most " + MAX_PLUGIN_SYSTEM_LENGTH + " characters");
        }
        dedupKey = dedupKey == null ? null : dedupKey.clone();
    }

    /** Defensive copy so the returned idempotency key can't mutate the record's. */
    @Override
    public byte @Nullable [] dedupKey() {
        return dedupKey == null ? null : dedupKey.clone();
    }
}
