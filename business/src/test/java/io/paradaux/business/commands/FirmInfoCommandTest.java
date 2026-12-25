package io.paradaux.business.commands;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmTransactionService;
import io.paradaux.business.threading.BusinessMessages;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

class FirmInfoCommandTest {
    private final FirmPlayerService players = mock(FirmPlayerService.class);
    private final FirmService firms = mock(FirmService.class);
    private final FirmTransactionService transactions = mock(FirmTransactionService.class);
    private final BusinessMessages message = mock(BusinessMessages.class);
    private final Player sender = mock(Player.class);
    private final FirmCommands command =
            new FirmCommands(players, null, firms, transactions, null, null, message, null);

    private Firm firm(Boolean archived, String proprietor) {
        Firm f = new Firm();
        f.setFirmId(7);
        f.setDisplayName("Acme");
        f.setProprietorUuid(proprietor);
        f.setArchived(archived);
        return f;
    }

    @Test
    void infoShowsTheProprietorUuidWhenThePlayerHasNoRow() {
        String owner = UUID.randomUUID().toString();
        when(firms.getAnyFirmByNameOrId("Acme")).thenReturn(firm(null, owner));
        when(players.findByUuid(owner)).thenReturn(Optional.empty());
        when(transactions.getFormattedAggregateBalance(7)).thenReturn("$1.00");

        command.info(sender, new FirmName("Acme"));

        verify(message)
                .send(
                        sender,
                        "business.firm.info",
                        "id",
                        7,
                        "firm",
                        "Acme",
                        "status",
                        "",
                        "owner",
                        owner,
                        "balance",
                        "$1.00",
                        "hq",
                        "N/A",
                        "discord",
                        "N/A");
    }

    @Test
    void listingsTreatAnUnsetArchivedFlagAsLive() {
        String owner = UUID.randomUUID().toString();
        when(players.findByUuid(anyString())).thenReturn(Optional.empty());
        when(firms.listAllFirms(org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of(firm(null, owner)));
        command.listAll(sender, 1);

        verify(message)
                .send(
                        sender,
                        "business.firm.list.line",
                        "ordinal",
                        1,
                        "firm",
                        "Acme",
                        "firmId",
                        7,
                        "owner",
                        owner,
                        "status",
                        "7");
    }
}
