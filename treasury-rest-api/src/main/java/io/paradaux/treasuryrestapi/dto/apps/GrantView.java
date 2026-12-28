package io.paradaux.treasuryrestapi.dto.apps;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/** A customer's grant of one account to an app, as API responses and events carry it. */
public record GrantView(
        String id,

        @Schema(allowableValues = {"PENDING", "ACTIVE", "DECLINED", "REVOKED", "EXPIRED"})
        String status,

        String playerUuid,
        String playerName,
        Long accountId,
        String accountName,
        List<String> permissions,
        String paymentLimit,
        String dailyLimit,
        Instant expiresAt,
        String customerRef) {}
