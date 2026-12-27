package io.paradaux.business.listeners;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.business.Business;
import io.paradaux.business.internal.model.wrapped.WrappedEdition;
import io.paradaux.business.internal.model.wrapped.WrappedRecap;
import io.paradaux.business.services.WrappedService;
import io.paradaux.business.services.WrappedService.FirmWrapped;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.treasury.api.FeatureFlagApi;
import java.util.List;
import java.util.UUID;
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
class WrappedRemindersTest {

    @Mock
    Business plugin;

    @Mock
    BusinessMessages messages;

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
    private WrappedReminders listener;

    @BeforeEach
    void setUp() {
        listener = new WrappedReminders(plugin, messages, flags, wrapped);
    }

    private static FirmWrapped recap(int firmId, String name) {
        WrappedRecap recap = new WrappedRecap(List.of(new WrappedRecap.Screen(
                "T", List.of(List.of(new WrappedRecap.Segment("x", WrappedRecap.Style.PLAIN))))));
        return new FirmWrapped(firmId, name, new WrappedEdition(2026, recap));
    }

    @Test
    void joinWithFlagOffSchedulesNothing() {
        when(flags.isEnabled("business.wrapped")).thenReturn(false);

        listener.join(new PlayerJoinEvent(player, Component.empty()));

        verifyNoInteractions(plugin, wrapped, messages);
    }

    @Test
    void joinWithFlagOnChecksAsynchronouslyAfterThreeSeconds() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(player.getUniqueId()).thenReturn(uuid);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(wrapped.pendingReminders(uuid)).thenReturn(List.of(recap(7, "Acme")));

        listener.join(new PlayerJoinEvent(player, Component.empty()));

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskLaterAsynchronously(eq(plugin), task.capture(), eq(60L));
        verify(wrapped, never()).pendingReminders(any());
        task.getValue().run();
        verify(messages).send(uuid, "business.wrapped.reminder", "year", 2026, "firm", "Acme", "firmId", 7);
    }

    @Test
    void severalFirmsGetOneMessageBetweenThem() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(wrapped.pendingReminders(uuid)).thenReturn(List.of(recap(7, "Acme"), recap(9, "Bolt")));

        listener.remind(uuid);

        verify(messages).send(uuid, "business.wrapped.reminder.many", "year", 2026, "count", 2);
        verifyNoMoreMessages();
    }

    private void verifyNoMoreMessages() {
        org.mockito.Mockito.verifyNoMoreInteractions(messages);
    }

    @Test
    void nothingPendingSendsNothing() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(wrapped.pendingReminders(uuid)).thenReturn(List.of());

        listener.remind(uuid);

        verify(wrapped).pendingReminders(uuid);
        verifyNoInteractions(messages);
    }

    @Test
    void flagSwitchedOffDuringTheDelaySendsNothingAndDoesNotQuery() {
        when(flags.isEnabled("business.wrapped")).thenReturn(false);

        listener.remind(uuid);

        verifyNoInteractions(wrapped, messages);
    }

    @Test
    void failureIsLoggedNotThrown() {
        when(flags.isEnabled("business.wrapped")).thenReturn(true);
        when(wrapped.pendingReminders(uuid)).thenThrow(new IllegalStateException("db down"));

        listener.remind(uuid);

        verifyNoInteractions(messages);
    }
}
