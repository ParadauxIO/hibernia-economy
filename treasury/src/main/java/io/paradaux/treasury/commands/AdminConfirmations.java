package io.paradaux.treasury.commands;

import io.paradaux.treasury.services.AdminConfirmationService;
import java.util.UUID;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** Shared confirm-token handling for the admin commands that ask before they act (ADT-300). */
final class AdminConfirmations {

    private AdminConfirmations() {}

    /**
     * Decides whether {@code action} may run now. A player must have previewed exactly this
     * action within the confirmation window and then re-run it with {@code confirm}; running
     * without {@code confirm} records the preview and returns {@code false}. Console and RCON
     * senders have no second call to make, so an explicit {@code confirm} argument alone is
     * accepted from them.
     */
    static boolean confirmed(
            AdminConfirmationService confirmations,
            CommandSender sender,
            UUID actor,
            String action,
            boolean confirmArgument) {
        if (!confirmArgument) {
            confirmations.request(actor, action);
            return false;
        }
        if (!(sender instanceof Player)) {
            return true;
        }
        return confirmations.consume(actor, action);
    }
}
