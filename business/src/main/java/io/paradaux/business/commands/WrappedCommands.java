package io.paradaux.business.commands;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.Business;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.dialogs.WrappedDialog;
import io.paradaux.business.dialogs.WrappedState;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.WrappedService;
import io.paradaux.business.services.WrappedService.FirmWrapped;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.hibernia.framework.commander.annotations.Arg;
import io.paradaux.hibernia.framework.commander.annotations.Async;
import io.paradaux.hibernia.framework.commander.annotations.Command;
import io.paradaux.hibernia.framework.commander.annotations.Description;
import io.paradaux.hibernia.framework.commander.annotations.Permission;
import io.paradaux.hibernia.framework.commander.annotations.Route;
import io.paradaux.hibernia.framework.commander.annotations.Sender;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.hibernia.framework.usher.DialogManager;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.List;
import java.util.Optional;
import org.bukkit.entity.Player;

/**
 * {@code /firm wrapped [firm]}: a firm's year-end recap (PAR-657), for its proprietor and current
 * employees. The service enforces who may read it; every refusal for a named firm is the same
 * message, so a player cannot learn whether a firm they are not part of has a recap.
 */
@Singleton
@Command({"db", "democracybusiness", "business", "firm", "company"})
public class WrappedCommands implements CommandHandler {

    private final Business plugin;
    private final BusinessMessages message;
    private final FeatureFlagApi flags;
    private final WrappedService wrapped;
    private final FirmService firms;
    private final DialogManager dialogs;

    @Inject
    public WrappedCommands(
            Business plugin,
            BusinessMessages message,
            FeatureFlagApi flags,
            WrappedService wrapped,
            FirmService firms,
            DialogManager dialogs) {
        this.plugin = plugin;
        this.message = message;
        this.flags = flags;
        this.wrapped = wrapped;
        this.firms = firms;
        this.dialogs = dialogs;
    }

    @Route("wrapped")
    @Permission("business.wrapped")
    @Async
    @Description("Open the year-end Wrapped recap of your firm")
    public void wrapped(@Sender Player player) {
        if (!flags.isEnabled(WrappedService.FLAG)) {
            message.send(player, "business.wrapped.disabled");
            return;
        }
        List<FirmWrapped> available = wrapped.available(player.getUniqueId());
        if (available.isEmpty()) {
            message.send(player, "business.wrapped.none-yours");
        } else if (available.size() == 1) {
            open(player, available.get(0).firmId());
        } else {
            message.send(player, "business.wrapped.choose");
            for (FirmWrapped firm : available) {
                message.send(player, "business.wrapped.choose.line", "firm", firm.firmName(), "firmId", firm.firmId());
            }
        }
    }

    @Route("wrapped <firm>")
    @Permission("business.wrapped")
    @Async
    @Description("Open a firm's year-end Wrapped recap")
    public void wrapped(@Sender Player player, @Arg("firm") FirmName firmRef) {
        if (!flags.isEnabled(WrappedService.FLAG)) {
            message.send(player, "business.wrapped.disabled");
            return;
        }
        Firm firm = firms.getFirmByNameOrId(firmRef.value());
        // An unknown firm, one the player is not part of and one with no recap all answer alike.
        if (firm == null || !open(player, firm.getFirmId())) {
            message.send(player, "business.wrapped.none");
        }
    }

    /** Shows the recap if the player may read it. Returns false, sending nothing, when there is none. */
    private boolean open(Player player, int firmId) {
        Optional<FirmWrapped> recap = wrapped.open(player.getUniqueId(), firmId);
        if (recap.isEmpty()) {
            return false;
        }
        WrappedState state = new WrappedState(recap.get().edition().recap());
        // Dialogs open on the main thread; the lookup above ran off it.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                dialogs.open(player, WrappedDialog.class, state);
            }
        });
        return true;
    }
}
