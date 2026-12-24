package io.paradaux.treasury.commands;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.hibernia.framework.usher.DialogManager;
import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.dialogs.WrappedDialog;
import io.paradaux.treasury.dialogs.WrappedState;
import io.paradaux.treasury.internal.model.wrapped.WrappedEdition;
import io.paradaux.treasury.internal.model.wrapped.WrappedRecap;
import io.paradaux.treasury.services.WrappedService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WrappedCommandTest {

    @Mock
    Treasury plugin;

    @Mock
    Message message;

    @Mock
    FeatureFlagApi flags;

    @Mock
    WrappedService wrapped;

    @Mock
    DialogManager dialogs;

    @Mock
    Player player;

    @Mock
    Server server;

    @Mock
    BukkitScheduler scheduler;

    private final UUID uuid = UUID.randomUUID();
    private WrappedCommand command;

    @BeforeEach
    void setUp() {
        command = new WrappedCommand(plugin, message, flags, wrapped, dialogs);
    }

    private static WrappedEdition edition() {
        WrappedRecap recap = new WrappedRecap(List.of(new WrappedRecap.Screen(
                "Your 2026", List.of(List.of(new WrappedRecap.Segment("hi", WrappedRecap.Style.PLAIN))))));
        return new WrappedEdition(2026, recap);
    }

    @Test
    void flagOffRepliesUnavailableAndDoesNothingElse() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(false);

        command.wrapped(player);

        verify(message).send(player, "treasury.wrapped.disabled");
        verifyNoInteractions(wrapped, dialogs, plugin);
    }

    @Test
    void noUsableRowRepliesNone() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(true);
        when(player.getUniqueId()).thenReturn(uuid);
        when(wrapped.open(uuid)).thenReturn(Optional.empty());

        command.wrapped(player);

        verify(message).send(player, "treasury.wrapped.none");
        verifyNoInteractions(dialogs, plugin);
    }

    @Test
    void rowPresentOpensTheDialogOnTheMainThreadOnFirstPage() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(true);
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.isOnline()).thenReturn(true);
        when(wrapped.open(uuid)).thenReturn(Optional.of(edition()));
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);

        command.wrapped(player);

        // Nothing is opened until the scheduled main-thread task runs.
        verify(dialogs, never()).open(any(), any(), any());
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTask(eq(plugin), task.capture());
        task.getValue().run();

        ArgumentCaptor<Object> state = ArgumentCaptor.forClass(Object.class);
        verify(dialogs).open(eq(player), eq(WrappedDialog.class), state.capture());
        org.assertj.core.api.Assertions.assertThat(state.getValue()).isInstanceOf(WrappedState.class);
        org.assertj.core.api.Assertions.assertThat(((WrappedState) state.getValue()).page())
                .isZero();
        verify(message, never()).send(any(Player.class), any());
    }

    @Test
    void playerWhoLeftBeforeTheMainThreadTaskGetsNoDialog() {
        when(flags.isEnabled("treasury.wrapped")).thenReturn(true);
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.isOnline()).thenReturn(false);
        when(wrapped.open(uuid)).thenReturn(Optional.of(edition()));
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);

        command.wrapped(player);

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTask(eq(plugin), task.capture());
        task.getValue().run();

        verify(dialogs, never()).open(any(), any(), any());
    }
}
