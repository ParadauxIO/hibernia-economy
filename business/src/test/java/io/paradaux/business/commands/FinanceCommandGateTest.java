package io.paradaux.business.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.business.commands.resolvers.ExactFirmPlayer;
import io.paradaux.business.commands.resolvers.FirmName;
import io.paradaux.business.commands.resolvers.OnlineFirmName;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.*;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.hibernia.testsupport.MessageText;
import io.paradaux.treasury.api.SalesQueryApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.api.market.SaleRow;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountType;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

class FinanceCommandGateTest {
    enum Operation {
        BALANCE,
        DEPOSIT,
        WITHDRAW,
        TRANSFER,
        PAY_PLAYER,
        PAY_BUSINESS,
        PAY_ACCOUNT,
        PAY_GOVERNMENT,
        TRANSACTIONS,
        FIRM_WITHDRAW,
        FIRM_PAY_PLAYER,
        FIRM_PAY_BUSINESS,
        FIRM_PAY_ACCOUNT,
        FIRM_PAY_GOVERNMENT,
        SEND,
        FIRM_TRANSACTIONS,
        SALES,
        SUMMARY,
        EXPORT
    }

    private final FirmService firms = mock(FirmService.class);
    private final FirmStaffService staff = mock(FirmStaffService.class);
    private final FirmTransactionService transactions = mock(FirmTransactionService.class);
    private final FirmNotificationService notifications = mock(FirmNotificationService.class);
    private final SalesQueryApi sales = mock(SalesQueryApi.class);
    private final FirmConfiguration config = mock(FirmConfiguration.class);
    private final TreasuryApi treasury = mock(TreasuryApi.class);
    private final BusinessMessages message = mock(BusinessMessages.class);
    private final Player player = mock(Player.class);
    private final FirmGate gate = new FirmGate(firms, staff, message);
    private final FirmAccountService firmAccounts = mock(FirmAccountService.class);
    private final AccountCommands accounts = new AccountCommands(
            firmAccounts, firms, gate, transactions, treasury, message, notifications, null, null, null);
    private final MiscCommands misc = new MiscCommands(firms, gate, transactions, treasury, message, notifications);
    private final SalesCommands salesCommands =
            new SalesCommands(sales, null, firms, staff, treasury, config, message, gate);

    private void run(Operation operation) {
        FirmName source = new FirmName("Acme");
        OnlineFirmName target = new OnlineFirmName("Globex");
        switch (operation) {
            case BALANCE -> accounts.accountBalance(player, source, 42);
            case DEPOSIT -> accounts.accountDeposit(player, source, 42, BigDecimal.TEN);
            case WITHDRAW -> accounts.accountWithdraw(player, source, 42, BigDecimal.TEN);
            case TRANSFER -> accounts.accountTransfer(player, source, 42, 51, BigDecimal.TEN);
            case PAY_PLAYER -> accounts.accountPayPlayer(player, source, 42, new ExactFirmPlayer(null), BigDecimal.TEN);
            case PAY_ACCOUNT -> accounts.accountPayAccount(player, source, 42, 88, BigDecimal.TEN);
            case PAY_GOVERNMENT -> accounts.accountPayGovernment(player, source, 42, "State", BigDecimal.TEN);
            case PAY_BUSINESS -> accounts.accountPayBusiness(player, source, 42, target, BigDecimal.TEN);
            case TRANSACTIONS -> accounts.accountTransactions(player, source, 42);
            case FIRM_WITHDRAW -> misc.withdraw(player, source, BigDecimal.TEN);
            case FIRM_PAY_PLAYER -> misc.payPlayer(player, source, new ExactFirmPlayer(null), BigDecimal.TEN);
            case FIRM_PAY_ACCOUNT -> accounts.payAccount(player, source, 88, BigDecimal.TEN);
            case FIRM_PAY_GOVERNMENT -> accounts.payGovernment(player, source, "State", BigDecimal.TEN);
            case FIRM_PAY_BUSINESS -> misc.payBusiness(player, source, target, BigDecimal.TEN);
            case SEND -> misc.send(player, source, target, BigDecimal.TEN);
            case FIRM_TRANSACTIONS -> misc.transactions(player, source);
            case SALES -> salesCommands.sales(player, source);
            case SUMMARY -> salesCommands.salesSummary(player, source);
            case EXPORT -> salesCommands.salesExport(player, source, 30);
        }
    }

    @ParameterizedTest
    @CsvSource({"BUY, sold, Sold 2x Dirt to Alex", "SELL, bought, Bought 2x Dirt from Alex"})
    void sales_describesTradeFromOwnerPerspective(String direction, String action, String expected) {
        Firm firm = new Firm();
        firm.setFirmId(12);
        when(firms.getFirmByNameOrId("Acme")).thenReturn(firm);
        UUID actor = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(actor);
        when(staff.hasPermission(12, actor, RolePermission.SALES_READ)).thenReturn(true);
        SaleRow row = SaleRow.builder()
                .occurredAt(LocalDateTime.of(2026, 1, 1, 12, 0))
                .direction(direction)
                .quantity(2)
                .itemName("Dirt")
                .customerName("Alex")
                .totalPrice(BigDecimal.TEN)
                .taxAmount(BigDecimal.ZERO)
                .build();
        when(sales.listSales(any())).thenReturn(List.of(row));

        run(Operation.SALES);

        String key = "business.sales.line." + action;
        ArgumentCaptor<Object[]> values = ArgumentCaptor.forClass(Object[].class);
        verify(message).send(eq(player), eq(key), values.capture());
        assertThat(MessageText.plain(key, values.getValue())).contains(expected);
    }

    @Test
    void paysOnlyTheRequestedAccountTypeAndSource() {
        UUID actor = UUID.randomUUID();
        Firm source = new Firm();
        source.setFirmId(12);
        when(player.getUniqueId()).thenReturn(actor);
        when(firms.getFirmByNameOrId("Acme")).thenReturn(source);
        when(staff.hasPermission(12, actor, RolePermission.MONEY_SPEND)).thenReturn(true);
        Account government = Account.builder().accountId(77).displayName("88").build();
        Firm recipient = new Firm();
        recipient.setFirmId(99);
        recipient.setDisplayName("Globex");
        source.setDisplayName("Acme");
        when(firmAccounts.getFirmIdByAccountId(88)).thenReturn(99);
        when(firms.getFirmById(99)).thenReturn(recipient);
        when(treasury.formatAmount(BigDecimal.TEN)).thenReturn("$10.00");
        Account numbered = Account.builder()
                .accountType(AccountType.BUSINESS)
                .accountId(88)
                .displayName("Savings")
                .build();
        when(treasury.getGovernmentAccountByName("88")).thenReturn(government);
        when(treasury.getAccountById(88)).thenReturn(numbered);

        accounts.payGovernment(player, new FirmName("Acme"), "88", BigDecimal.TEN, "permit fee");
        verify(transactions).payAccount(12, null, government, actor, BigDecimal.TEN, "permit fee");
        run(Operation.PAY_ACCOUNT);
        verify(transactions).payAccount(12, 42, numbered, actor, BigDecimal.TEN, null);

        verify(notifications)
                .notifyFirmExcept(
                        99,
                        actor,
                        "business.notify.transfer.incoming",
                        "firm",
                        "Globex",
                        "amount",
                        "$10.00",
                        "sender",
                        "Acme");
        run(Operation.PAY_GOVERNMENT);
        verify(message).send(player, "business.finance.pay.unknown-account");
        verifyNoMoreInteractions(transactions);
    }

    @Test
    void financialStaffCanWithdrawAndReadSalesButCannotToggleNotifications() {
        UUID actor = UUID.randomUUID();
        Firm source = new Firm();
        source.setFirmId(12);
        source.setDisplayName("Acme");
        when(player.getUniqueId()).thenReturn(actor);
        when(firms.getFirmByNameOrId("Acme")).thenReturn(source);
        when(staff.hasPermission(12, actor, RolePermission.MONEY_SPEND)).thenReturn(true);

        when(staff.hasPermission(12, actor, RolePermission.SALES_READ)).thenReturn(true);
        run(Operation.FIRM_WITHDRAW);
        verify(transactions).withdraw(12, actor, BigDecimal.TEN, null);
        run(Operation.SALES);
        verify(sales).listSales(argThat(query -> query.getFirmId().equals(12)));
        verify(message).send(player, "business.sales.empty", "firm", "Acme");

        salesCommands.salesToggle(player, new FirmName("Acme"));
        verify(message).send(player, "business.general.no-permission");
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void unauthorizedCallerCannotReadOrMoveFirmMoney(Operation operation) {
        Firm source = new Firm();
        source.setFirmId(12);
        Firm target = new Firm();
        target.setFirmId(99);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(firms.getFirmByNameOrId("Acme")).thenReturn(source);
        when(firms.getFirmByNameOrId("Globex")).thenReturn(target);

        run(operation);

        verify(message).send(player, "business.general.no-permission");
        verifyNoMoreInteractions(message);
        verifyNoInteractions(transactions, sales, config, treasury, notifications);
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void missingSourceStopsWithoutSideEffects(Operation operation) {
        run(operation);
        switch (operation) {
            case FIRM_WITHDRAW, FIRM_PAY_PLAYER, FIRM_PAY_BUSINESS, FIRM_PAY_ACCOUNT, FIRM_PAY_GOVERNMENT, SEND ->
                verify(message).send(player, "business.firm.not-found", "firm", "Acme");
            default -> verify(message).send(player, "business.general.firm-not-found");
        }
        verifyNoMoreInteractions(message);
        verifyNoInteractions(transactions, sales, config, treasury, notifications, staff);
    }

    @ParameterizedTest
    @EnumSource(
            value = Operation.class,
            names = {"PAY_BUSINESS", "FIRM_PAY_BUSINESS", "SEND"})
    void sameFirmRejectionStillPrecedesAuthorization(Operation operation) {
        Firm source = new Firm();
        source.setFirmId(12);
        when(firms.getFirmByNameOrId("Acme")).thenReturn(source);
        when(firms.getFirmByNameOrId("Globex")).thenReturn(source);
        run(operation);
        verify(message).send(player, "business.finance.pay.same-firm");
        verifyNoMoreInteractions(message);
        verifyNoInteractions(transactions, staff, notifications);
    }
}
