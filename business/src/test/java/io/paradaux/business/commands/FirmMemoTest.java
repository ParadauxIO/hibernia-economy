package io.paradaux.business.commands;

import static java.math.BigDecimal.TEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.business.commands.resolvers.ExactFirmPlayer;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.commands.resolvers.OnlineFirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.FirmPlayer;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.services.*;
import io.paradaux.business.services.impl.FirmTransactionServiceImpl;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.TransferRequest;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class FirmMemoTest {
    private final FirmService firms = mock(FirmService.class);
    private final FirmAccountsMapper links = mock(FirmAccountsMapper.class);

    private void firm(String name, int id, int account) {
        Firm firm = new Firm();
        firm.setFirmId(id);
        firm.setDisplayName(name);
        firm.setDefaultAccountId(account);
        when(firms.getFirmByNameOrId(name)).thenReturn(firm);
        when(firms.getFirmById(id)).thenReturn(firm);
        when(links.isFirmAccount(id, account)).thenReturn(true);
    }

    @Test
    void defaultAndNamedAccountCommandsPassMemoAndTransactionDetailsToTreasury() {
        firm("Acme", 1, 10);
        firm("Globex", 2, 20);
        when(links.isFirmAccount(1, 42)).thenReturn(true);
        Player sender = mock(Player.class);
        UUID actor = UUID.randomUUID();
        when(sender.getUniqueId()).thenReturn(actor);
        when(firms.isProprietor(1, actor)).thenReturn(true);
        FirmPlayer recipient = new FirmPlayer();
        recipient.setPlayerUuid(UUID.randomUUID().toString());
        recipient.setCurrentName("Alex");
        FirmPlayerService players = mock(FirmPlayerService.class);
        when(players.findByUuid(recipient.getUniqueId())).thenReturn(java.util.Optional.of(recipient));

        TreasuryApi treasury = mock(TreasuryApi.class);
        when(treasury.resolveOrCreatePersonal(actor))
                .thenReturn(Account.builder().accountId(5).build());
        when(treasury.resolveOrCreatePersonal(recipient.getUniqueId()))
                .thenReturn(Account.builder().accountId(6).build());
        for (int id : new int[] {10, 42}) {
            when(treasury.getAccountById(id))
                    .thenReturn(Account.builder().accountId(id).build());
            when(treasury.canAccessAccount(actor, id)).thenReturn(true);
        }
        when(treasury.hasFunds(anyInt(), eq(TEN))).thenReturn(true);
        var transfers = new FirmTransactionServiceImpl(firms, treasury, links, players);
        var messages = mock(BusinessMessages.class);
        var gate = new FirmGate(firms, mock(FirmStaffService.class), messages);
        var notifications = mock(FirmNotificationService.class);
        var misc = new MiscCommands(firms, gate, transfers, treasury, messages, notifications);
        var accounts =
                new AccountCommands(null, firms, gate, transfers, treasury, messages, notifications, null, null, null);
        var source = new FirmName("Acme");
        var target = new OnlineFirmName("Globex");
        String memo = " Invoice   42 ";
        misc.withdraw(sender, source, TEN, memo);
        misc.payPlayer(sender, source, new ExactFirmPlayer(recipient), TEN, memo);
        misc.payBusiness(sender, source, target, TEN, memo);
        accounts.accountDeposit(sender, source, 42, TEN, memo);
        accounts.accountWithdraw(sender, source, 42, TEN, memo);
        accounts.accountPayInto(sender, source, 42, TEN, memo);
        accounts.accountPayPlayer(sender, source, 42, new ExactFirmPlayer(recipient), TEN, memo);
        accounts.accountPayBusiness(sender, source, 42, target, TEN, memo);

        var requests = ArgumentCaptor.forClass(TransferRequest.class);
        verify(treasury, times(8)).transfer(requests.capture());
        assertThat(requests.getAllValues())
                .extracting(TransferRequest::message)
                .containsExactly(
                        "Business withdrawal: Invoice 42",
                        "Business payment: Acme -> Alex: Invoice 42",
                        "Business payment: Acme -> Globex: Invoice 42",
                        "Business deposit: Invoice 42",
                        "Business withdrawal: Invoice 42",
                        "Business payment: " + actor + " -> Acme #42: Invoice 42",
                        "Business payment: Acme #42 -> Alex: Invoice 42",
                        "Business payment: Acme #42 -> Globex: Invoice 42");
    }
}
