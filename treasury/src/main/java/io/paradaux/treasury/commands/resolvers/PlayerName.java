package io.paradaux.treasury.commands.resolvers;

/**
 * Argument type for a command parameter that names a player the economy already knows.
 * Carries the typed token verbatim; the command turns it into a
 * {@link KnownPlayer} with {@link KnownPlayerLookup#find}, off the main thread. A
 * distinct type (rather than {@code OfflinePlayer}) keeps the framework from rejecting
 * a name that is not in the server's usercache before the command runs (ADT-252).
 */
public record PlayerName(String value) {}
