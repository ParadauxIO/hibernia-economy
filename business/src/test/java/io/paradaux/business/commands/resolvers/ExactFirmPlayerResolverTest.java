package io.paradaux.business.commands.resolvers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.services.FirmPlayerNameIndex;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.hibernia.framework.commander.annotations.Route;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** {@link ExactFirmPlayerResolver} accepts a UUID or an exact name only (ADT-258). */
@ExtendWith(MockitoExtension.class)
class ExactFirmPlayerResolverTest {

    @Mock
    FirmPlayerService players;

    @Mock
    FirmPlayerNameIndex nameIndex;

    private ExactFirmPlayerResolver resolver() {
        return new ExactFirmPlayerResolver(players, nameIndex);
    }

    private static FirmPlayer player(UUID uuid, String name) {
        FirmPlayer p = new FirmPlayer();
        p.setPlayerUuid(uuid.toString());
        p.setCurrentName(name);
        return p;
    }

    @Test
    void resolve_exactName_returnsPlayer() {
        FirmPlayer fp = player(UUID.randomUUID(), "Alexander");
        when(players.findByName("Alexander")).thenReturn(Optional.of(fp));
        assertThat(resolver().resolve("Alexander", null)).contains(new ExactFirmPlayer(fp));
    }

    @Test
    void resolve_uuid_returnsPlayer() {
        UUID id = UUID.randomUUID();
        FirmPlayer fp = player(id, "Alexander");
        when(players.findByUuid(id)).thenReturn(Optional.of(fp));
        assertThat(resolver().resolve(id.toString(), null)).contains(new ExactFirmPlayer(fp));
    }

    @Test
    void resolve_uniquePrefix_isRefusedWithoutPrefixSearch() {
        when(players.findByName("Alex")).thenReturn(Optional.empty());
        assertThat(resolver().resolve("Alex", null)).isEmpty();
        verify(players, never()).searchByPrefix(anyString(), anyInt());
    }

    @Test
    void resolve_blank_isEmpty() {
        assertThat(resolver().resolve(" ", null)).isEmpty();
        assertThat(resolver().resolve(null, null)).isEmpty();
    }

    /** Every money-moving and staff-changing route takes an exact player; read-only routes do not. */
    @Test
    void moneyAndStaffRoutes_takeAnExactPlayer() {
        Map<Class<?>, java.util.List<String>> routes = Map.of(
                io.paradaux.business.commands.MiscCommands.class, java.util.List.of("pay player "),
                io.paradaux.business.commands.AccountCommands.class, java.util.List.of("account pay player "),
                io.paradaux.business.commands.StaffCommands.class,
                        java.util.List.of("assign ", "fire ", "staff promote ", "staff demote "));
        for (var entry : routes.entrySet()) {
            for (String prefix : entry.getValue()) {
                int seen = 0;
                for (Method m : entry.getKey().getDeclaredMethods()) {
                    Route r = m.getAnnotation(Route.class);
                    if (r == null || !r.value().startsWith(prefix)) continue;
                    seen++;
                    assertThat(m.getParameterTypes())
                            .as(r.value())
                            .contains(ExactFirmPlayer.class)
                            .doesNotContain(FirmPlayer.class);
                }
                assertThat(seen).as(prefix).isPositive();
            }
        }
    }
}
