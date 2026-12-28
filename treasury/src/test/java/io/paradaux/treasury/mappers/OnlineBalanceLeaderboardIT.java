package io.paradaux.treasury.mappers;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.model.Page;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.model.economy.BalanceEntry;
import io.paradaux.treasury.model.economy.TransferRequest;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@code /baltop online} ranks only the given owners' active personal balances (PAR-658). */
class OnlineBalanceLeaderboardIT extends IntegrationTestBase {

    private AccountService accounts;
    private LedgerService ledger;

    @BeforeEach
    void setUp() {
        accounts = injector.getInstance(AccountService.class);
        ledger = injector.getInstance(LedgerService.class);
        ledger.bootstrapGovernmentAccounts();
    }

    @Test
    void ranksOnlyTheOwnersActivePersonalBalancesRichestFirstAndPagesThem() {
        UUID poorest = UUID.randomUUID();
        UUID middle = UUID.randomUUID();
        UUID richest = UUID.randomUUID();
        UUID archived = UUID.randomUUID();
        UUID offline = UUID.randomUUID();
        fund(accounts.createAccount(AccountType.PERSONAL, poorest, "Poorest"), "10.00");
        fund(accounts.createAccount(AccountType.PERSONAL, middle, "Middle"), "20.00");
        fund(accounts.createAccount(AccountType.PERSONAL, richest, "Richest"), "30.00");
        Account archivedAccount = accounts.createAccount(AccountType.PERSONAL, archived, "Archived");
        fund(archivedAccount, "1000.00");
        accounts.archiveAccount(archivedAccount.getAccountId());
        // Richer than everyone, but not in the owner set.
        fund(accounts.createAccount(AccountType.PERSONAL, offline, "Offline"), "5000.00");
        // A firm owned by an online player is business money, not theirs.
        fund(accounts.createAccount(AccountType.BUSINESS, richest, "Richest Firm"), "9000.00");

        List<UUID> online = List.of(poorest, middle, richest, archived);

        Page<BalanceEntry> first = accounts.getTopBalancesAmong(online, 0, 2);
        assertThat(first.items()).extracting(BalanceEntry::getDisplayName).containsExactly("Richest", "Middle");
        assertThat(first.items())
                .extracting(BalanceEntry::getBalance)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("30.00"), new BigDecimal("20.00"));
        assertThat(first.totalCount()).isEqualTo(3);
        assertThat(first.totalPages()).isEqualTo(2);
        assertThat(first.hasMore()).isTrue();

        Page<BalanceEntry> second = accounts.getTopBalancesAmong(online, 2, 2);
        assertThat(second.items()).extracting(BalanceEntry::getDisplayName).containsExactly("Poorest");
        assertThat(second.pageNumber()).isEqualTo(2);
        assertThat(second.hasMore()).isFalse();

        assertThat(accounts.getTopBalancesAmong(online, 10, 2).items()).isEmpty();
        assertThat(accounts.getTopBalancesAmong(List.of(), 0, 10).items()).isEmpty();
        assertThat(accounts.getTopBalancesAmong(List.of(UUID.randomUUID()), 0, 10)
                        .items())
                .isEmpty();
    }

    private void fund(Account target, String amount) {
        Account source = accounts.getGovernmentAccountByName("starting-balances");
        ledger.transfer(new TransferRequest(
                source.getAccountId(),
                target.getAccountId(),
                new BigDecimal(amount),
                "test seed",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));
    }
}
