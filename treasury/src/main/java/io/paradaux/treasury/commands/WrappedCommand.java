package io.paradaux.treasury.commands;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.commander.annotations.Async;
import io.paradaux.hibernia.framework.commander.annotations.Command;
import io.paradaux.hibernia.framework.commander.annotations.Description;
import io.paradaux.hibernia.framework.commander.annotations.Permission;
import io.paradaux.hibernia.framework.commander.annotations.Route;
import io.paradaux.hibernia.framework.commander.annotations.Sender;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.hibernia.framework.usher.DialogManager;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.dialogs.WrappedDialog;
import io.paradaux.treasury.dialogs.WrappedState;
import io.paradaux.treasury.internal.model.wrapped.WrappedEdition;
import io.paradaux.treasury.services.WrappedService;
import java.util.Optional;
import org.bukkit.entity.Player;

/**
 * {@code /treasury wrapped}: the year-end recap (PAR-654). A separate handler on the shared
 * {@code treasury} root, which the command manager merges with {@link TreasuryCommand}. The
 * class-level permission is the route's permission, and keeps the root visible to everyone who
 * can run it.
 */
@Command({"treasury", "tr"})
@Permission("treasury.command.wrapped")
public class WrappedCommand implements CommandHandler {

    private final Treasury plugin;
    private final Message message;
    private final FeatureFlagApi flags;
    private final WrappedService wrapped;
    private final DialogManager dialogs;

    @Inject
    public WrappedCommand(
            Treasury plugin, Message message, FeatureFlagApi flags, WrappedService wrapped, DialogManager dialogs) {
        this.plugin = plugin;
        this.message = message;
        this.flags = flags;
        this.wrapped = wrapped;
        this.dialogs = dialogs;
    }

    @Route("wrapped")
    @Async
    @Description("Open your year-end Wrapped recap")
    public void wrapped(@Sender Player player) {
        if (!flags.isEnabled(WrappedService.FLAG)) {
            message.send(player, "treasury.wrapped.disabled");
            return;
        }
        Optional<WrappedEdition> edition = wrapped.open(player.getUniqueId());
        if (edition.isEmpty()) {
            message.send(player, "treasury.wrapped.none");
            return;
        }
        WrappedState state = new WrappedState(edition.get().recap());
        // Dialogs open on the main thread; the lookup above ran off it.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                dialogs.open(player, WrappedDialog.class, state);
            }
        });
    }
}
