package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.mappers.LedgerMapper;
import io.paradaux.treasury.model.economy.LedgerTxn;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.utils.Idempotency;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Players brought in by {@code ops/economy-import} already have their opening balance. The importer
 * marks that with a ledger entry under the starting-balance key, even for a player who had nothing,
 * so Treasury must not pay them a starting balance when it finds their account at zero.
 */
class ImportedBalanceIT extends IntegrationTestBase {

    private LedgerService ledgerService;
    private AccountMapper accountMapper;
    private AccountService accountService;

    @BeforeEach
    void setUp() {
        ledgerService = injector.getInstance(LedgerService.class);
        accountMapper = injector.getInstance(AccountMapper.class);
        accountService = injector.getInstance(AccountService.class);
        ledgerService.bootstrapGovernmentAccounts();
    }

    @Test
    void importedPlayerWithNothing_isNotPaidAStartingBalance() {
        UUID player = importPlayerWithNothing();

        int accountId = ledgerService.resolveOrCreatePersonal(player).getAccountId();

        assertThat(balance(accountId)).isEqualByComparingTo("0.00");
    }

    @Test
    void importedPlayerWhoSpendsEverything_isNotPaidAStartingBalance() {
        UUID player = importPlayerWithNothing();
        ledgerService.vaultDeposit("test", player, new BigDecimal("25.00"), "in", player, null, null);
        ledgerService.vaultWithdraw("test", player, new BigDecimal("25.00"), "out", player, null, null);

        int accountId = ledgerService.resolveOrCreatePersonal(player).getAccountId();

        assertThat(balance(accountId)).isEqualByComparingTo("0.00");
    }

    /** The rows the importer writes for a player whose old balance was zero. */
    private UUID importPlayerWithNothing() {
        UUID player = UUID.randomUUID();
        accountService.getOrCreatePersonalAccountId(player);
        injector.getInstance(LedgerMapper.class)
                .insertTxnEntity(LedgerTxn.builder()
                        .message("EssentialsX import for " + player)
                        .initiatorUuid(TreasuryConstants.VIRTUAL_TREASURY_INITIATOR)
                        .pluginSystem(TreasuryConstants.INGEST_ACCOUNT_NAME)
                        .clientDedupKey(Idempotency.sha256("starting-balance:" + player))
                        .build());
        return player;
    }

    private BigDecimal balance(int accountId) {
        return accountMapper.readBalance(accountId).getBalance();
    }
}
