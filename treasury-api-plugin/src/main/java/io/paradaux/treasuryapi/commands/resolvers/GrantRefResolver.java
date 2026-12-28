package io.paradaux.treasuryapi.commands.resolvers;

import com.google.inject.Inject;
import io.paradaux.hibernia.framework.commander.spi.ParameterResolver;
import io.paradaux.treasuryapi.services.PendingGrantCache;
import java.util.List;
import java.util.Optional;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

public class GrantRefResolver implements ParameterResolver<GrantRef> {

    private final PendingGrantCache cache;

    @Inject
    public GrantRefResolver(PendingGrantCache cache) {
        this.cache = cache;
    }

    @Override
    public Class<GrantRef> type() {
        return GrantRef.class;
    }

    @Override
    public Optional<GrantRef> resolve(String input, CommandSender sender) {
        return Optional.of(new GrantRef(input));
    }

    @Override
    public List<String> suggestions(String prefix, CommandSender sender) {
        if (!(sender instanceof Player player)) return List.of();
        return cache.get(player.getUniqueId()).stream()
                .filter(id -> id.startsWith(prefix))
                .toList();
    }
}
