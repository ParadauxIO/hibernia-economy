package io.paradaux.treasuryapi.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.paradaux.treasuryapi.commands.resolvers.GrantRefResolver;
import io.paradaux.treasuryapi.services.PendingGrantCache;
import java.util.List;
import java.util.UUID;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

class GrantRefResolverTest {

    @Test
    void completesOnlyThePlayersOwnPendingGrants() {
        PendingGrantCache cache = new PendingGrantCache();
        Player player = mock(Player.class);
        UUID uuid = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(uuid);
        cache.put(uuid, List.of("abc", "abd"));
        cache.put(UUID.randomUUID(), List.of("abz"));
        GrantRefResolver resolver = new GrantRefResolver(cache);

        assertThat(resolver.suggestions("ab", player)).containsExactly("abc", "abd");
        assertThat(resolver.suggestions("abd", player)).containsExactly("abd");
        assertThat(resolver.suggestions("", mock(CommandSender.class))).isEmpty();
    }
}
