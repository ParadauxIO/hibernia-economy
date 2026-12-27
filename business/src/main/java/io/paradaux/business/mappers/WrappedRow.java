package io.paradaux.business.mappers;

/**
 * The columns of a {@code business_wrapped} row that Business reads, with the firm's name and what
 * this reader has done with it. {@code facts} and {@code captions} belong to the operator script
 * and are never read here.
 *
 * @param firmId the firm the recap is for
 * @param firmName the firm's display name, player-written
 * @param edition the calendar year the recap covers
 * @param recap the recap JSON
 * @param opened whether this player has opened it ({@code business_wrapped_opened} has their row)
 * @param recent whether it was built within the window the query was given
 */
public record WrappedRow(int firmId, String firmName, int edition, String recap, boolean opened, boolean recent) {}
