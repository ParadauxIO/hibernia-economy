package io.paradaux.treasuryrestapi.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * Response body for the admin firm rename. The first five fields are exactly those of
 * {@link FirmResponse}. {@code renamedAccountIds} is present only when the request asked for the
 * corporate-account label rename (an empty list means nothing matched); it is omitted otherwise,
 * so a plain rename returns the same JSON as before.
 */
public record FirmRenameResponse(
        long firmId,
        String displayName,
        String discordUrl,
        String hqRegion,
        boolean archived,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<Long> renamedAccountIds) {

    public static FirmRenameResponse of(FirmResponse firm, List<Long> renamedAccountIds) {
        return new FirmRenameResponse(
                firm.firmId(),
                firm.displayName(),
                firm.discordUrl(),
                firm.hqRegion(),
                firm.archived(),
                renamedAccountIds);
    }
}
