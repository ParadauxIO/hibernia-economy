package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.internal.model.config.EconomyConfiguration;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ADT-244: a starting balance of zero grants nothing and must not break account resolution. */
class StartingBalanceDisabledIT extends IntegrationTestBase {

    private LedgerService ledgerService;
    private AccountMapper accountMapper;

    @BeforeEach
    void setUp() throws Exception {
        ledgerService = injector.getInstance(LedgerService.class);
        accountMapper = injector.getInstance(AccountMapper.class);
        ledgerService.bootstrapGovernmentAccounts();
        EconomyConfiguration economy = injector.getInstance(EconomyConfiguration.class);
        Field field = EconomyConfiguration.class.getDeclaredField("startingBalance");
        field.setAccessible(true);
        field.set(economy, BigDecimal.ZERO);
    }

    @Test
    void resolveOrCreatePersonal_withZeroStartingBalance_createsAnUnfundedAccount() {
        UUID player = UUID.randomUUID();

        Account created = ledgerService.resolveOrCreatePersonal(player);

        assertThat(accountMapper.readBalance(created.getAccountId()).getBalance())
                .isEqualByComparingTo("0.00");
        // Resolving again, now that the zero-balance account exists, also succeeds.
        assertThat(ledgerService.resolveOrCreatePersonal(player).getAccountId()).isEqualTo(created.getAccountId());
    }

    @Test
    void vaultDeposit_withZeroStartingBalance_succeedsForANewPlayer() {
        UUID player = UUID.randomUUID();

        ledgerService.vaultDeposit("test", player, new BigDecimal("25.00"), "deposit", player, null, null);

        int accountId = injector.getInstance(io.paradaux.treasury.services.AccountService.class)
                .getPersonalAccountId(player);
        assertThat(accountMapper.readBalance(accountId).getBalance()).isEqualByComparingTo("25.00");
    }
}
