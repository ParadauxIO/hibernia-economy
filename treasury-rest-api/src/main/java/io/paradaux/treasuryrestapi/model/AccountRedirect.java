package io.paradaux.treasuryrestapi.model;

import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One row of {@code account_redirects}: Vault calls made for {@code playerUuid} use
 * {@code accountId} instead of that player's personal wallet.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AccountRedirect {
    private UUID playerUuid;
    private long accountId;
    private String note;
}
