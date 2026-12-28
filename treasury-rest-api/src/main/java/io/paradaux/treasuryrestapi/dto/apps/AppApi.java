package io.paradaux.treasuryrestapi.dto.apps;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/** Request and response bodies of the app-facing API. */
public final class AppApi {

    private AppApi() {}

    public record AppInfo(
            String appId,
            String name,
            String description,

            @Schema(allowableValues = {"ACTIVE", "SUSPENDED", "PAUSED"})
            String status,

            @Schema(description = "False until staff approve a version; until then only the developer can grant access")
            boolean approved,

            List<String> permissions) {}

    @Schema(name = "AppGrantPage")
    public record Grants(
            List<GrantView> grants,

            @Schema(description = "Pass as 'after' for the next page; null on the last page")
            String nextCursor) {}

    public record LinkRequest(
            @Schema(description = "Your reference for the customer, returned on the grant")
            String customerRef,

            @Schema(description = "Default 1440 (1 day), at most 10080 (7 days)")
            Integer expiresInMinutes) {}

    public record Link(
            String token,

            @Schema(description = "Path on the Explorer site to send the customer to")
            String path,

            Instant expiresAt) {
        @Override
        public String toString() {
            return "Link[expiresAt=" + expiresAt + "]";
        }
    }

    @Schema(name = "AppAccount")
    public record Account(
            long accountId,
            String accountName,
            @Schema(description = "Only with balance.read") String balance) {}

    public record Payment(Long toAccountId, String amount, String memo) {}
}
