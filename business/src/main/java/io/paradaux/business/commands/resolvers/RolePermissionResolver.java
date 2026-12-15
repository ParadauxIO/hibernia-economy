package io.paradaux.business.commands.resolvers;

import io.paradaux.business.model.RolePermission;
import io.paradaux.business.utils.Suggestions;
import io.paradaux.hibernia.framework.commander.spi.ParameterResolver;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.bukkit.command.CommandSender;

/** Accept the old bundle names, but guide players towards individual actions. */
public final class RolePermissionResolver implements ParameterResolver<RolePermission> {
    private final FeatureFlagApi flags;

    @com.google.inject.Inject
    public RolePermissionResolver(FeatureFlagApi flags) {
        this.flags = flags;
    }

    private static final List<String> ACTIONS = Arrays.stream(RolePermission.values())
            .filter(p -> p != RolePermission.DEFAULT && p.actions().contains(p))
            .map(RolePermission::getNode)
            .toList();

    @Override
    public Class<RolePermission> type() {
        return RolePermission.class;
    }

    @Override
    public Optional<RolePermission> resolve(String token, CommandSender sender) {
        try {
            RolePermission permission = RolePermission.fromString(token);
            return permission == RolePermission.DEFAULT ? Optional.empty() : Optional.of(permission);
        } catch (IllegalArgumentException unknown) {
            return Optional.empty();
        }
    }

    @Override
    public List<String> suggestions(String prefix, CommandSender sender) {
        var choices =
                flags.isEnabled("business.permissions.enabled") ? ACTIONS : List.of("ADMIN", "FINANCIAL", "CHESTSHOP");
        return Suggestions.match(choices, prefix, choices.size());
    }
}
