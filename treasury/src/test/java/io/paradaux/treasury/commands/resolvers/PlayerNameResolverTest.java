package io.paradaux.treasury.commands.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.paradaux.treasury.services.cache.OnlinePlayerRoster;
import java.util.UUID;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

/** ADT-252: a name outside the usercache must reach the command instead of being rejected. */
class PlayerNameResolverTest {

    private final OnlinePlayerRoster roster = new OnlinePlayerRoster();
    private final PlayerNameResolver resolver = new PlayerNameResolver(roster);
    private final CommandSender sender = mock(CommandSender.class);

    @Test
    void resolve_neverRejectsTheTypedName() {
        assertThat(resolver.resolve("NeverCached", sender)).contains(new PlayerName("NeverCached"));
    }

    @Test
    void suggestions_comeFromTheOnlineRoster() {
        roster.add(UUID.randomUUID(), "Alice");
        roster.add(UUID.randomUUID(), "Bob");

        assertThat(resolver.suggestions("Al", sender)).containsExactly("Alice");
    }
}
