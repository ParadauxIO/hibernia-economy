package io.paradaux.business.commands.resolvers;

import io.paradaux.business.internal.model.FirmPlayer;

/**
 * A player command argument that resolves only from a UUID or an exact
 * (case-insensitive) name, never from a name prefix. Used by the commands that move
 * money or change staff, where acting on a near match is not acceptable (ADT-258).
 * Read-only commands keep {@link FirmPlayer}, which also accepts a unique prefix.
 */
public record ExactFirmPlayer(FirmPlayer player) {}
