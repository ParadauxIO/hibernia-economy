package io.paradaux.treasury.commands;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.commands.resolvers.KnownPlayerLookup;
import io.paradaux.treasury.commands.resolvers.PlayerName;
import io.paradaux.treasury.internal.model.config.EconomyConfiguration;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.PlayerDirectoryService;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** ADT-252: /eco accepts a player the economy knows even if the usercache does not. */
class EcoCommandTest {

    private AccountService accountService;
    private LedgerService ledgerService;
    private PlayerDirectoryService directory;
    private Message message;
    private CommandSender sender;
    private MockedStatic<Bukkit> bukkit;
    private EcoCommand command;

    @BeforeEach
    void setUp() {
        accountService = mock(AccountService.class);
        ledgerService = mock(LedgerService.class);
        directory = mock(PlayerDirectoryService.class);
        message = mock(Message.class);
        sender = mock(CommandSender.class);
        when(sender.getName()).thenReturn("Admin");
        bukkit = mockStatic(Bukkit.class);
        command = new EcoCommand(
                accountService,
                ledgerService,
                message,
                mock(EconomyConfiguration.class),
                new KnownPlayerLookup(directory));
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    void give_playerOutsideTheUsercacheKnownToTheDirectory_isPaid() {
        UUID uuid = UUID.randomUUID();
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("Dodrio3")).thenReturn(null);
        when(directory.resolveUuidByName("Dodrio3")).thenReturn(Optional.of(uuid));
        when(directory.resolveNameByUuid(uuid)).thenReturn(Optional.of("Dodrio3"));
        when(accountService.formatAmount(any())).thenReturn("$5.00");

        command.give(sender, new PlayerName("Dodrio3"), new BigDecimal("5.00"));

        verify(ledgerService).adminGive(eq(uuid), eq(new BigDecimal("5.00")), eq("Admin give by Admin"), any());
        verify(message, never()).send(sender, "treasury.general.unknown-player");
    }

    @Test
    void give_unknownPlayer_isRefused() {
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("ghost")).thenReturn(null);
        when(directory.resolveUuidByName("ghost")).thenReturn(Optional.empty());

        command.give(sender, new PlayerName("ghost"), new BigDecimal("5.00"));

        verify(message).send(sender, "treasury.general.unknown-player");
        verify(ledgerService, never()).adminGive(any(), any(), any(), any());
    }
}
