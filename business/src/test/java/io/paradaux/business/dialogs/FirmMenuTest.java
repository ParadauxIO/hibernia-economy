package io.paradaux.business.dialogs;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.usher.DialogFlow;
import java.util.List;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FirmMenuTest {
    private final FirmMenu menu = new FirmMenu();
    private final Player player = mock(Player.class);
    private final DialogFlow flow = mock(DialogFlow.class);
    private final FirmMenu.State state =
            new FirmMenu.State(42, "Acme", "$100.00", List.of("12 · Main ★"), List.of("Alex · Owner"));

    @BeforeEach
    void setup() {
        when(flow.player()).thenReturn(player);
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission(anyString())).thenReturn(true);
    }

    @Test
    void moneyJourneyDispatchesOnceAndIgnoresOldCallbacks() {
        assertThat(menu.money(flow).inputs())
                .extracting(i -> i.key())
                .contains("operation", "amount", "target", "memo");
        assertThat(menu.money(flow).inputs()).extracting(i -> i.width()).containsOnly(240);
        menu.submit("PAY_PLAYER", "Alex", null, "10.25", " Invoice 42 ", state, flow);
        menu.submit("PAY_PLAYER", "Alex", null, "10.25", " Invoice 42 ", state, flow);
        menu.back(state, flow);
        verify(player, times(1)).performCommand("firm pay player 42 Alex 10.25 Invoice 42");
        verify(player, times(1)).performCommand(anyString());
        verify(flow, times(1)).close();
    }

    @Test
    void rejectsMultilineMemoAndAllowsRetryWithoutAMemo() {
        assertThatThrownBy(() -> menu.submit("DEPOSIT", "", null, "10", "note\nnext", state, flow))
                .isInstanceOf(BadCommandException.class);
        menu.submit("DEPOSIT", "", null, "10", "  ", state, flow);
        verify(player).performCommand("firm deposit 42 10");
    }

    @Test
    void revokingPermissionAfterOpeningFormPreventsSubmission() {
        menu.money(flow);
        when(player.hasPermission("business.finance")).thenReturn(false);
        assertThatThrownBy(() -> menu.submit("WITHDRAW", "", null, "10", null, state, flow))
                .isInstanceOf(NoPermissionException.class);
        verify(player, never()).performCommand(anyString());
        assertThat(menu.money(flow).inputs().getFirst().options())
                .extracting(o -> o.id())
                .containsExactly("DEPOSIT", "PAY_INTO");
    }

    @Test
    void depositFollowsThePayPermissionRatherThanTheFinancePermission() {
        when(player.hasPermission("business.pay")).thenReturn(false);
        assertThat(menu.money(flow).inputs().getFirst().options())
                .extracting(o -> o.id())
                .doesNotContain("DEPOSIT", "PAY_INTO")
                .contains("WITHDRAW");
        assertThatThrownBy(() -> menu.submit("DEPOSIT", "", null, "10", null, state, flow))
                .isInstanceOf(NoPermissionException.class);
        verify(player, never()).performCommand(anyString());
    }

    @Test
    void commandRejectedByTheParser_isReportedAsInvalidInputAndTheSessionIsConsumed() {
        doThrow(new org.bukkit.command.CommandException("Unhandled exception executing command"))
                .when(player)
                .performCommand(anyString());

        assertThatThrownBy(() -> menu.submit("HIRE", "Alex", null, null, null, state, flow))
                .isInstanceOf(BadCommandException.class)
                .hasMessage("business.menu.invalid");

        verify(player, times(1)).performCommand("firm hire 42 Alex");
        verify(flow, times(1)).close();
        // The session is spent: a repeated callback does not run the command again.
        menu.submit("HIRE", "Alex", null, null, null, state, flow);
        verify(player, times(1)).performCommand(anyString());
    }

    @Test
    void menuPermissionIsRecheckedAtSubmission() {
        when(player.hasPermission("business.menu")).thenReturn(false);
        menu.submit("HIRE", "Alex", null, null, null, state, flow);
        verify(player, never()).performCommand(anyString());
    }

    @Test
    void staffAndAccountFormsUseExistingAuthorizedCommands() {
        assertThat(menu.staff(flow).inputs().getFirst().options())
                .extracting(o -> o.id())
                .containsExactly("HIRE", "FIRE");
        assertThat(menu.accounts(state, flow).inputs().getFirst().options())
                .extracting(o -> o.id())
                .containsExactly("CREATE_ACCOUNT", "DEFAULT_ACCOUNT");
        assertThat(FirmMenu.Operation.HIRE.command(42, "Alex", null)).isEqualTo("firm hire 42 Alex");
        assertThat(FirmMenu.Operation.FIRE.command(42, "Alex", null)).isEqualTo("firm fire 42 Alex");
        assertThat(FirmMenu.Operation.DEFAULT_ACCOUNT.command(42, "12", null))
                .isEqualTo("firm account setdefault 42 12");
        assertThat(FirmMenu.Operation.CREATE_ACCOUNT.command(42, "Savings", null))
                .isEqualTo("firm account create 42 Savings");
        assertThat(FirmMenu.Operation.DEPOSIT.command(42, "ignored", "1.00")).isEqualTo("firm deposit 42 1.00");
        assertThat(FirmMenu.Operation.PAY_FIRM.command(42, "99", "2")).isEqualTo("firm pay business 42 99 2");
    }

    @Test
    void rejectsMissingFieldsAndRouteInjectionBeforeConsumingSession() {
        for (String target : List.of("", "Alex confirm", "Alex\nconfirm", "Alex\u0000")) {
            assertThatThrownBy(() -> menu.submit("FIRE", target, null, null, null, state, flow))
                    .isInstanceOf(BadCommandException.class);
        }
        assertThatThrownBy(() -> menu.submit("DEPOSIT", "", null, null, null, state, flow))
                .isInstanceOf(BadCommandException.class);
        assertThatThrownBy(() -> menu.submit("ADMIN", "Alex", null, "1", null, state, flow))
                .isInstanceOf(BadCommandException.class);
        menu.submit("FIRE", "Alex", null, null, null, state, flow);
        verify(player).performCommand("firm fire 42 Alex");
    }

    @Test
    void rejectsTargetsThatTheCommandArgumentCannotParse() {
        for (String account : List.of("abc", "99999999999", "1,2", "0", "-3")) {
            assertThatThrownBy(() -> menu.submit("DEFAULT_ACCOUNT", null, account, null, null, state, flow))
                    .isInstanceOf(BadCommandException.class);
        }
        assertThatThrownBy(() -> menu.submit("HIRE", "\u00c1lex", null, null, null, state, flow))
                .isInstanceOf(BadCommandException.class);
        assertThatThrownBy(() -> menu.submit("PAY_FIRM", "Acme Ltd", null, "1", null, state, flow))
                .isInstanceOf(BadCommandException.class);
        assertThatThrownBy(() -> menu.submit("CREATE_ACCOUNT", "My Savings", null, null, null, state, flow))
                .isInstanceOf(BadCommandException.class);
        assertThatThrownBy(() -> menu.submit("CREATE_ACCOUNT", "Caf\u00e9", null, null, null, state, flow))
                .isInstanceOf(BadCommandException.class);
        verify(player, never()).performCommand(anyString());
    }

    @Test
    void payFirmTakesAnySingleWordAsTheTargetFirm() {
        // The command looks the word up as a firm id or name, so the menu does not narrow it further.
        menu.submit("PAY_FIRM", "O'Neill&Co", null, "1", null, state, flow);
        verify(player).performCommand("firm pay business 42 O'Neill&Co 1");
    }

    @Test
    void defaultAccountUsesTheSelectedAccountAndCreateAccountUsesTheName() {
        menu.submit("DEFAULT_ACCOUNT", "ignored name", "12", null, null, state, flow);
        verify(player).performCommand("firm account setdefault 42 12");
        var other = new FirmMenu.State(42, "Acme", "$1", List.of("12 \u00b7 Main"), List.of());
        menu.submit("CREATE_ACCOUNT", "Savings", "12", null, null, other, flow);
        verify(player).performCommand("firm account create 42 Savings");
    }

    @Test
    void accountsScreenOffersTheFirmsAccountsAsAnOptionList() {
        var inputs = menu.accounts(state, flow).inputs();
        assertThat(inputs).extracting(i -> i.key()).contains("operation", "target", "account");
        var account = inputs.stream()
                .filter(i -> i.key().equals("account"))
                .findFirst()
                .orElseThrow();
        assertThat(account.options()).extracting(o -> o.id()).containsExactly("12");
    }

    @Test
    void commandRejectedByTheParserIsReportedAsInvalidInput() {
        doThrow(new org.bukkit.command.CommandException("bad")).when(player).performCommand(anyString());
        assertThatThrownBy(() -> menu.submit("FIRE", "Alex", null, null, null, state, flow))
                .isInstanceOf(BadCommandException.class);
    }
}
