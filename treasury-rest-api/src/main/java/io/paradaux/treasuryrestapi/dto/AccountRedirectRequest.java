package io.paradaux.treasuryrestapi.dto;

import jakarta.validation.constraints.NotNull;

/**
 * Body for creating or changing a Vault account redirect (admin).
 *
 * @param accountId the government account the player's Vault calls should use
 * @param note why the redirect exists; optional
 * @param expectedAccountId the account the caller last saw the redirect pointing at, or
 *     {@code null} when it expects no redirect to exist yet. The write is refused if the
 *     stored redirect differs, so an out-of-date form cannot overwrite a newer change.
 */
public record AccountRedirectRequest(@NotNull Long accountId, String note, Long expectedAccountId) {}
