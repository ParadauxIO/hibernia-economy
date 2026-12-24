package io.paradaux.treasuryrestapi.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Admin firm-rename request body. {@code newName} follows the in-game name rules.
 *
 * <p>{@code renameCorporateAccount} is opt-in (absent means false): when true the firm's
 * live-linked accounts labelled {@code "<old name> Corporate Account"} or
 * {@code "<old name> Corporate Account (<firm id>)"} are relabelled with the new name in the same
 * transaction, so the old name stops resolving to the firm through the account label.
 */
public record FirmRenameRequest(@NotBlank String newName, Boolean renameCorporateAccount) {

    public boolean shouldRenameCorporateAccount() {
        return Boolean.TRUE.equals(renameCorporateAccount);
    }
}
