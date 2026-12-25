package io.paradaux.treasury.mappers;

/**
 * The columns of a {@code treasury_wrapped} row that Treasury reads. {@code facts} and
 * {@code captions} belong to the operator script and are never read here.
 *
 * @param edition the calendar year the recap covers
 * @param recap the recap JSON
 * @param opened whether the player has opened it ({@code opened_at} is set)
 * @param recent whether it was built within the window the query was given
 */
public record WrappedRow(int edition, String recap, boolean opened, boolean recent) {}
