package io.paradaux.treasury.events;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.services.WrappedService;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WrappedReminderListenerTest {

    @Mock
    Treasury plugin;

    @Mock
    Message message;

    @Mock
    FeatureFlagApi flags;

    @Mock
    WrappedService wrapped;

    @Mock
    Server server;

    @Mock
    BukkitScheduler scheduler;

    @Mock
    Player player;

    private final UUID uuid = UUID.randomUUID();
    private WrappedReminderListener listener;

    @BeforeEach
    void setUp() {
        listener = new WrappedReminderListener(plugin, message, flags, wrapped);
    }

    private PlayerJoinEvent join() {
        return new PlayerJoinEvent(player, Component.empty());
    }

    @Test
    void joinWithFlagOffSchedulesNothing() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(false);

        listener.onJoin(join());

        verifyNoInteractions(plugin, wrapped, message);
    }

    @Test
    void joinWithFlagOnChecksAsynchronouslyAfterThreeSeconds() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(true);
        when(player.getUniqueId()).thenReturn(uuid);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(wrapped.pendingReminder(uuid)).thenReturn(OptionalInt.of(2026));

        listener.onJoin(join());

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskLaterAsynchronously(eq(plugin), task.capture(), eq(60L));
        verify(wrapped, never()).pendingReminder(any());
        task.getValue().run();
        verify(message).send(uuid, "treasury.wrapped.reminder", "year", 2026);
    }

    @Test
    void noPendingRecapSendsNothing() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(true);
        when(wrapped.pendingReminder(uuid)).thenReturn(OptionalInt.empty());

        listener.remind(uuid);

        verify(wrapped).pendingReminder(uuid);
        verifyNoInteractions(message);
    }

    @Test
    void flagSwitchedOffDuringTheDelaySendsNothingAndDoesNotQuery() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(false);

        listener.remind(uuid);

        verifyNoInteractions(wrapped, message);
    }

    @Test
    void failureIsLoggedNotThrown() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(true);
        when(wrapped.pendingReminder(uuid)).thenThrow(new IllegalStateException("db down"));
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));

        listener.remind(uuid);

        verifyNoInteractions(message);
        verify(plugin).getLogger();
    }
}
