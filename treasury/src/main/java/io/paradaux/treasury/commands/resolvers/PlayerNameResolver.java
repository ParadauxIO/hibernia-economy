package io.paradaux.treasury.commands.resolvers;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.hibernia.framework.commander.spi.ParameterResolver;
import io.paradaux.treasury.services.cache.OnlinePlayerRoster;
import java.util.List;
import java.util.Optional;
import org.bukkit.command.CommandSender;

/**
 * Binding and suggestion resolver for {@link PlayerName}. {@link #resolve} never returns
 * empty, so the framework does not short-circuit with its generic "Invalid player"
 * message for a name outside the usercache; the command decides whether the economy
 * knows the player and owns the rejection message. Suggestions come from the online
 * roster, which is safe to read off the main thread.
 */
@Singleton
public class PlayerNameResolver implements ParameterResolver<PlayerName> {

    private static final int MAX_SUGGESTIONS = 20;

    private final OnlinePlayerRoster onlineRoster;

    @Inject
    public PlayerNameResolver(OnlinePlayerRoster onlineRoster) {
        this.onlineRoster = onlineRoster;
    }

    @Override
    public Class<PlayerName> type() {
        return PlayerName.class;
    }

    @Override
    public Optional<PlayerName> resolve(String token, CommandSender sender) {
        return Optional.of(new PlayerName(token));
    }

    @Override
    public List<String> suggestions(String prefix, CommandSender sender) {
        return onlineRoster.suggestions(prefix, MAX_SUGGESTIONS);
    }
}
