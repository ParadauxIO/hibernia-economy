package io.paradaux.chestshop.listeners;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.paradaux.chestshop.services.AccountService;
import io.paradaux.chestshop.services.TransactionService;
import io.paradaux.chestshop.support.ServerTest;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;

class PlayerConnectListenerTest extends ServerTest {

    @Test
    void aPlayerQuitDropsTheirQueuedTradesAndNotificationCooldowns() {
        TransactionService transactions = mock(TransactionService.class);
        server.getPluginManager()
                .registerEvents(
                        new PlayerConnectListener(mock(AccountService.class), transactions),
                        MockBukkit.createMockPlugin());
        Player quitter = server.addPlayer("quitter");

        server.getPluginManager()
                .callEvent(new PlayerQuitEvent(quitter, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));

        verify(transactions).clearNotificationCooldowns(quitter.getUniqueId());
        verify(transactions).cancelQueuedTrades(quitter.getUniqueId());
        verifyNoMoreInteractions(transactions);
    }
}
