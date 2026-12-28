package io.paradaux.treasuryapi.commands.resolvers;

/** A grant id as typed; its own type so tab completion can offer the player's pending grants. */
public record GrantRef(String id) {}
