package io.paradaux.business.commands;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.paradaux.business.internal.model.*;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.*;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.Account;
import java.util.*;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BusinessSuggestionsTest {
    private final UUID actor = UUID.randomUUID();
    private final FirmService firms = mock(FirmService.class);
    private final FirmStaffService staff = mock(FirmStaffService.class);
    private final FirmAccountService accounts = mock(FirmAccountService.class);
    private final FirmRoleService roles = mock(FirmRoleService.class);
    private final FirmChoiceService requests = mock(FirmChoiceService.class);
    private final DirectDebitService debits = mock(DirectDebitService.class);
    private final Queue<Runnable> jobs = new ArrayDeque<>();
    private final BusinessSuggestions suggestions = new BusinessSuggestions(
            firms,
            staff,
            accounts,
            roles,
            requests,
            mock(FirmSuggestionCache.class),
            mock(TreasuryApi.class),
            debits,
            jobs::add);

    @SuppressWarnings("unchecked")
    private final CommandContext<CommandSourceStack> ctx = mock(CommandContext.class);

    @BeforeEach
    void setup() {
        var player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(actor);
        var source = mock(CommandSourceStack.class);
        when(source.getSender()).thenReturn(player);
        when(ctx.getSource()).thenReturn(source);
        when(ctx.getArgument("firm", String.class)).thenReturn("Acme");
        var firm = new Firm();
        firm.setFirmId(12);
        when(firms.getFirmByNameOrId("Acme")).thenReturn(firm);
    }

    private List<Suggestion> complete(String path) throws Exception {
        var output = suggestions.providers().get(path).getSuggestions(ctx, new SuggestionsBuilder("", 0));
        jobs.remove().run();
        return output.join().getList();
    }

    @Test
    void offerCompletionCoalescesPrefixesWithoutLookingUpMembership() throws Exception {
        when(requests.pendingFirmNames(actor.toString())).thenReturn(List.of("West", "North"));
        var provider = suggestions.providers().get("firm offer accept <firm>");
        var first = provider.getSuggestions(ctx, new SuggestionsBuilder("", 0));
        var second = provider.getSuggestions(ctx, new SuggestionsBuilder("we", 0));
        verifyNoInteractions(requests);
        assertThat(jobs).hasSize(1);
        jobs.remove().run();
        assertThat(first.join().getList()).hasSize(2);
        assertThat(second.join().getList()).extracting(Suggestion::getText).containsExactly("West");
        verifyNoInteractions(staff);
    }

    @Test
    void transferExcludesSourceAndArchivedAccountsAndRechecksAccess() throws Exception {
        String path = "firm account transfer <firm> <fromAccountId> <toAccountId>";
        when(ctx.getArgument("fromAccountId", Integer.class)).thenReturn(41);
        when(staff.hasPermission(12, actor, RolePermission.MONEY_SPEND)).thenReturn(true, false);
        when(accounts.listAccounts(12))
                .thenReturn(List.of(
                        Account.builder().accountId(41).displayName("Source").build(),
                        Account.builder().accountId(73).displayName("Payroll").build(),
                        Account.builder()
                                .accountId(74)
                                .isArchived(true)
                                .displayName("Old")
                                .build()));
        var result = complete(path);
        assertThat(result).extracting(Suggestion::getText).containsExactly("73");
        assertThat(result.getFirst().getTooltip().getString()).isEqualTo("Payroll");
        assertThat(complete(path)).isEmpty();
        verify(accounts, times(1)).listAccounts(12);
    }

    @Test
    void mandateIdsRespectActionAndFeatureFlag() throws Exception {
        var mandate = new io.paradaux.business.internal.model.directdebit.DirectDebitMandate();
        mandate.setMandateId(32L);
        mandate.setStatus(io.paradaux.business.internal.model.directdebit.DirectDebitStatus.SUSPENDED);
        when(debits.isEnabled()).thenReturn(true, true, false);
        when(debits.listForPayer(actor)).thenReturn(List.of(mandate));
        assertThat(complete("firm debit accept <id>")).isEmpty();
        assertThat(complete("firm debit resume <id>"))
                .extracting(Suggestion::getText)
                .containsExactly("32");
        assertThat(complete("firm debit resume <id>")).isEmpty();
        verify(debits, times(2)).listForPayer(actor);
    }

    @Test
    void permissionSuggestionsDependOnRoleAndOperation() throws Exception {
        when(ctx.getArgument("role", String.class)).thenReturn("Manager");
        when(staff.hasPermission(12, actor, RolePermission.ROLES_MANAGE)).thenReturn(true);
        when(roles.getFirmRoles(12)).thenReturn(List.of(new FirmRole(12, "Manager", 2)));
        when(roles.getFirmRolePermissions(12, "Manager"))
                .thenReturn(List.of(new FirmRolePermission(12, "Manager", RolePermission.FINANCIAL)));
        assertThat(complete("firm role permission remove <firm> <role> <permission>"))
                .extracting(Suggestion::getText)
                .containsExactly("FINANCIAL");
        assertThat(complete("firm staff role permission add <firm> <role> <permission>"))
                .extracting(Suggestion::getText)
                .contains("ADMIN", "CHESTSHOP")
                .doesNotContain("FINANCIAL", "DEFAULT", "money.spend");

        when(requests.granularEnabled()).thenReturn(true);
        when(roles.getFirmRolePermissions(12, "Manager"))
                .thenReturn(List.of(new FirmRolePermission(12, "Manager", RolePermission.FINANCE_BALANCE)));
        assertThat(complete("firm role permission remove <firm> <role> <permission>"))
                .extracting(Suggestion::getText)
                .containsExactly("finance.balance");
        assertThat(complete("firm role permission add <firm> <role> <permission>"))
                .extracting(Suggestion::getText)
                .contains("money.spend")
                .doesNotContain("finance.balance", "ADMIN", "DEFAULT");
    }

    @Test
    void balanceGrantDoesNotExposePaymentSources() throws Exception {
        when(requests.permittedFirms(actor.toString(), RolePermission.FINANCE_BALANCE))
                .thenReturn(List.of("Acme"));
        when(staff.hasPermission(12, actor, RolePermission.FINANCE_BALANCE)).thenReturn(true);
        when(accounts.listAccounts(12))
                .thenReturn(List.of(
                        Account.builder().accountId(7).displayName("Payroll").build()));
        assertThat(complete("firm account balance <firm>"))
                .extracting(Suggestion::getText)
                .containsExactly("Acme");
        assertThat(complete("firm account balance <firm> <accountId>"))
                .extracting(Suggestion::getText)
                .containsExactly("7");
        assertThat(complete("firm account pay player <firm>")).isEmpty();
        assertThat(complete("firm account pay player <firm> <accountId>")).isEmpty();
    }
}
