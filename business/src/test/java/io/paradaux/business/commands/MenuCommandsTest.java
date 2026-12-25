package io.paradaux.business.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.business.dialogs.FirmDashboard;
import io.paradaux.business.dialogs.FirmMenu;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.services.*;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.hibernia.framework.curator.MenuManager;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockito.ArgumentCaptor;

class MenuCommandsTest {
    @Test
    void chooserExcludesArchivedFirms() {
        var server = MockBukkit.mock();
        try {
            var plugin = MockBukkit.createMockPlugin();
            var player = server.addPlayer();
            player.setOp(true);
            var firms = mock(FirmService.class);
            var players = mock(FirmPlayerService.class);
            var menus = mock(MenuManager.class);
            var active = firm(1, false);
            var archived = firm(2, true);
            when(firms.listOwnedOrMemberFirms(player.getUniqueId())).thenReturn(List.of(archived, active));
            when(players.findByUuid(anyString())).thenReturn(Optional.empty());
            var command = new MenuCommands(
                    firms,
                    mock(FirmTransactionService.class),
                    mock(FirmAccountService.class),
                    mock(FirmStaffService.class),
                    players,
                    menus,
                    plugin,
                    mock(BusinessMessages.class),
                    new io.paradaux.business.threading.MainThreadAccess(null));
            command.menu(player);
            server.getScheduler().performOneTick();
            var state = ArgumentCaptor.forClass(FirmMenu.State.class);
            verify(menus).open(eq(player), eq(FirmDashboard.class), state.capture());
            var flow = mock(io.paradaux.hibernia.framework.curator.MenuFlow.class);
            var message = mock(io.paradaux.hibernia.framework.i18n.Message.class);
            when(message.component(anyString())).thenReturn(net.kyori.adventure.text.Component.empty());
            when(message.component(anyString(), any(), any())).thenReturn(net.kyori.adventure.text.Component.empty());
            var view = new FirmDashboard(message, null, key -> false).main(state.getValue(), flow);
            assertThat(view.items(0).values())
                    .filteredOn(i -> "select".equals(i.action()))
                    .extracting(i -> i.payload())
                    .containsExactly("1");
        } finally {
            MockBukkit.unmock();
        }
    }

    @Test
    void menuForeignFirm_withoutTheMenuNodes_rendersNoDataAndOpensNothing() {
        var server = MockBukkit.mock();
        try {
            var plugin = MockBukkit.createMockPlugin();
            var player = server.addPlayer();
            var firms = mock(FirmService.class);
            var transactions = mock(FirmTransactionService.class);
            var accounts = mock(FirmAccountService.class);
            var staff = mock(FirmStaffService.class);
            var menus = mock(MenuManager.class);
            var messages = mock(BusinessMessages.class);
            when(firms.getFirmByNameOrId("Acme")).thenReturn(firm(7, false));
            var command = new MenuCommands(
                    firms,
                    transactions,
                    accounts,
                    staff,
                    mock(FirmPlayerService.class),
                    menus,
                    plugin,
                    messages,
                    new io.paradaux.business.threading.MainThreadAccess(null));

            command.menu(player, new io.paradaux.business.commands.resolvers.FirmName("Acme"));
            server.getScheduler().performOneTick();

            verify(messages).send(player, "business.general.no-permission");
            verifyNoInteractions(transactions, accounts, staff, menus);
        } finally {
            MockBukkit.unmock();
        }
    }

    /** ADT-239: a firm's balance, account list and staff list are public, so the nodes alone gate them. */
    @Test
    void menuForeignFirm_withTheDefaultNodes_showsTheFirmsPublicLines() throws Exception {
        var server = MockBukkit.mock();
        try {
            var plugin = MockBukkit.createMockPlugin();
            var player = server.addPlayer();
            for (String node : List.of(
                    "business.menu",
                    "business.info",
                    "business.finance",
                    "business.account.list",
                    "business.staff.list")) {
                player.addAttachment(plugin, node, true);
            }
            var firms = mock(FirmService.class);
            var transactions = mock(FirmTransactionService.class);
            var accounts = mock(FirmAccountService.class);
            var staff = mock(FirmStaffService.class);
            var players = mock(FirmPlayerService.class);
            var menus = mock(MenuManager.class);
            when(firms.getFirmByNameOrId("Acme")).thenReturn(firm(7, false));
            when(transactions.getFormattedAggregateBalance(7)).thenReturn("$5.00");
            when(accounts.listAccounts(7))
                    .thenReturn(List.of(io.paradaux.treasury.model.economy.Account.builder()
                            .accountId(3)
                            .displayName("Main")
                            .build()));
            var employee = new io.paradaux.business.internal.model.FirmEmployee();
            employee.setPlayerUuid("emp-uuid");
            employee.setRoleName("Clerk");
            when(staff.getCurrentEmployees(7)).thenReturn(List.of(employee));
            when(players.findByUuid(anyString())).thenReturn(Optional.empty());
            var command = new MenuCommands(
                    firms,
                    transactions,
                    accounts,
                    staff,
                    players,
                    menus,
                    plugin,
                    mock(BusinessMessages.class),
                    new io.paradaux.business.threading.MainThreadAccess(null));

            command.menu(player, new io.paradaux.business.commands.resolvers.FirmName("Acme"));
            server.getScheduler().performOneTick();

            var state = ArgumentCaptor.forClass(FirmMenu.State.class);
            verify(menus).open(eq(player), eq(FirmDashboard.class), state.capture());
            assertThat(field(state.getValue(), "balance")).isEqualTo("$5.00");
            assertThat(field(state.getValue(), "accounts")).isEqualTo(List.of("3 · Main"));
            assertThat(field(state.getValue(), "staff")).isEqualTo(List.of("emp-uuid · Clerk"));
        } finally {
            MockBukkit.unmock();
        }
    }

    private static Object field(Object target, String name) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private Firm firm(int id, boolean archived) {
        var firm = new Firm();
        firm.setFirmId(id);
        firm.setDisplayName("Firm " + id);
        firm.setProprietorUuid("owner-uuid");
        firm.setArchived(archived);
        return firm;
    }
}
