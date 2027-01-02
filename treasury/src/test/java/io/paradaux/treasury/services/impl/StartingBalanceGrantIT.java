package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The starting balance goes to new players once, never to an existing account that is at zero. */
class StartingBalanceGrantIT extends IntegrationTestBase {

    private LedgerService ledger;
    private AccountService accounts;
    private final UUID player = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        ledger = injector.getInstance(LedgerService.class);
        accounts = injector.getInstance(AccountService.class);
        ledger.bootstrapGovernmentAccounts();
    }

    /** An imported account: it exists, but no starting balance was ever recorded for it. */
    private int importedAccount() {
        return accounts.getOrCreatePersonalAccountId(player);
    }

    private void assertBalance(int accountId, String expected) {
        assertThat(accounts.getBalanceReadOnly(accountId)).isEqualByComparingTo(expected);
    }

    @Test
    void returningPlayerWithAnImportedAccountAtZero_isNotPaid() {
        int account = importedAccount();

        ledger.onboardPlayer(player, false);

        assertBalance(account, "0.00");
    }

    @Test
    void returningPlayerWhoSpentAnImportedBalance_isNotPaidAgain() {
        int account = importedAccount();
        ledger.adminGive(player, new BigDecimal("402.87"), "imported balance", UUID.randomUUID());
        ledger.adminTake(player, new BigDecimal("402.87"), "spent", UUID.randomUUID());

        ledger.onboardPlayer(player, false);

        assertBalance(account, "0.00");
    }

    @Test
    void resolvingAnExistingAccountAtZero_paysNothing() {
        int account = importedAccount();

        assertThat(ledger.resolveOrCreatePersonal(player).getAccountId()).isEqualTo(account);
        assertBalance(account, "0.00");

        ledger.vaultDeposit("test", player, new BigDecimal("25.00"), "deposit", player, null, null);
        assertBalance(account, "25.00");
    }

    @Test
    void newPlayerIsPaidOnce_evenAfterSpendingItAll() {
        int account = ledger.onboardPlayer(player, true).getAccountId();
        assertBalance(account, "10000.00");
        ledger.adminTake(player, new BigDecimal("10000.00"), "spent", UUID.randomUUID());

        ledger.onboardPlayer(player, true);
        ledger.onboardPlayer(player, false);

        assertBalance(account, "0.00");
    }

    @Test
    void playerPaidBeforeTheirFirstJoin_stillGetsTheStartingBalance() {
        int account = importedAccount();
        ledger.adminGive(player, new BigDecimal("50.00"), "salary", UUID.randomUUID());

        ledger.onboardPlayer(player, true);

        assertBalance(account, "10050.00");
    }

    @Test
    void newOwnerOfAnAccountThatWasAlreadyFunded_isNotPaidOnTheirFirstJoin() throws Exception {
        int account = ledger.onboardPlayer(player, true).getAccountId();
        UUID newOwner = UUID.randomUUID();
        try (var connection = dataSource.getConnection();
                var move = connection.prepareStatement(
                        "UPDATE accounts SET owner_uuid_bin = UNHEX(?) WHERE account_id = ?")) {
            move.setString(1, newOwner.toString().replace("-", ""));
            move.setInt(2, account);
            assertThat(move.executeUpdate()).isEqualTo(1);
        }

        assertThat(ledger.onboardPlayer(newOwner, true).getAccountId()).isEqualTo(account);

        assertBalance(account, "10000.00");
    }

    @Test
    void returningPlayerWithNoAccount_getsAFundedOne() {
        // The account creation failed on the first join, so the next join has to do it.
        assertBalance(ledger.onboardPlayer(player, false).getAccountId(), "10000.00");
    }
}
