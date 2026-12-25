package io.paradaux.treasuryrestapi.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Body for retiring the name of a player whose UUID redirects to a government account (admin).
 *
 * @param expectedAccountId the government account the caller last saw the player's redirect
 *     pointing at; the request is refused if the redirect now points elsewhere
 * @param expectedName the name the caller last saw the player holding; the request is
 *     refused if the player is now called something else
 */
public record RetirePlayerNameRequest(
        @NotNull Long expectedAccountId, @NotBlank String expectedName) {}
