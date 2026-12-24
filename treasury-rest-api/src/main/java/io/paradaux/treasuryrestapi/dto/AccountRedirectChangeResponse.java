package io.paradaux.treasuryrestapi.dto;

import io.paradaux.treasuryrestapi.model.AccountRedirect;

/**
 * What an admin redirect write changed, as read inside the same transaction:
 * {@code previous} is {@code null} for a new redirect and {@code current} is
 * {@code null} after a removal. The explorer records both in its audit trail.
 */
public record AccountRedirectChangeResponse(AccountRedirect previous, AccountRedirect current) {}
