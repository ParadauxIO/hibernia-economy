package io.paradaux.treasuryrestapi.dto;

import java.util.UUID;

/**
 * What retiring a player's name changed.
 *
 * @param playerUuid the player who no longer holds the name
 * @param accountId the government account their UUID redirects to
 * @param retiredName the name that was removed from the player
 */
public record RetirePlayerNameResponse(UUID playerUuid, long accountId, String retiredName) {}
