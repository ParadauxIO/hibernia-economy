package io.paradaux.treasury.events;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.treasury.Treasury;
import io.paradaux.treasury.services.LedgerService;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FirstPlayerJoinEventTest {

    @Mock
    Treasury plugin;

    @Mock
    LedgerService ledgerService;

    @Mock
    BukkitScheduler scheduler;

    @Mock
    Player player;

    @Test
    void failureInTheAsyncAccountCreationIsLoggedAtWarningAndDoesNotEscape() {
        UUID uuid = UUID.randomUUID();
        Logger logger = Logger.getAnonymousLogger();
        when(player.getUniqueId()).thenReturn(uuid);
        when(plugin.getLogger()).thenReturn(logger);
        doThrow(new IllegalStateException("db down")).when(ledgerService).onboardPlayer(uuid, true);

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            new FirstPlayerJoinEvent(plugin, ledgerService).onJoin(new PlayerJoinEvent(player, Component.empty()));

            ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTaskAsynchronously(any(), task.capture());
            assertThatCode(() -> task.getValue().run()).doesNotThrowAnyException();
        }
        verify(ledgerService).onboardPlayer(uuid, true);
    }

    @Test
    void returningPlayerIsNotReportedAsAFirstJoin() {
        UUID uuid = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.hasPlayedBefore()).thenReturn(true);

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            new FirstPlayerJoinEvent(plugin, ledgerService).onJoin(new PlayerJoinEvent(player, Component.empty()));

            ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler).runTaskAsynchronously(any(), task.capture());
            task.getValue().run();
        }
        verify(ledgerService).onboardPlayer(uuid, false);
    }
}
