package io.paradaux.treasury.internal.model.wrapped;

/** A usable recap together with the edition (calendar year) it covers. */
public record WrappedEdition(int edition, WrappedRecap recap) {}
