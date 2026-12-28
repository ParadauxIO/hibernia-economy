package io.paradaux.treasuryapi.commands;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.commander.annotations.*;
import io.paradaux.hibernia.framework.commander.spi.CommandHandler;
import io.paradaux.treasuryapi.commands.resolvers.GrantRef;
import io.paradaux.treasuryapi.listeners.DeveloperAppSessions;
import org.bukkit.entity.Player;

/**
 * {@code /treasuryapi apps}. A class of its own because only a permission on the class hides
 * routes: a permission on a route still completes it and answers "no permission".
 * {@link DeveloperAppSessions} gives the permission to players the feature is open to.
 */
@Command({"treasuryapi"})
@Permission(DeveloperAppSessions.PERMISSION)
public class DeveloperAppCommand implements CommandHandler {

    @Inject
    private DeveloperAppHandler handler;

    @Route("apps")
    @Async
    @Description("List app access requests waiting for you")
    public void apps(@Sender Player sender) {
        handler.doList(sender);
    }

    @Route("apps confirm <grantId>")
    @Async
    @Description("Give an app the access it asked for")
    public void appsConfirm(@Sender Player sender, @Arg("grantId") GrantRef grant) {
        handler.doConfirm(sender, grant.id());
    }

    @Route("apps decline <grantId>")
    @Async
    @Description("Refuse an app access request")
    public void appsDecline(@Sender Player sender, @Arg("grantId") GrantRef grant) {
        handler.doDecline(sender, grant.id());
    }
}
