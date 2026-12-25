package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ADT-245: a cached UUID-to-account mapping is confirmed against the current owner. */
class PersonalAccountOwnerChangeIT extends IntegrationTestBase {

    private LedgerService ledgerService;
    private AccountService accountService;
    private AccountMapper accountMapper;

    @BeforeEach
    void setUp() {
        ledgerService = injector.getInstance(LedgerService.class);
        accountService = injector.getInstance(AccountService.class);
        accountMapper = injector.getInstance(AccountMapper.class);
        ledgerService.bootstrapGovernmentAccounts();
    }

    @Test
    void vaultWithdraw_afterOwnerChange_doesNotDebitTheAccountOfTheNewOwner() throws Exception {
        UUID previousOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();
        ledgerService.vaultDeposit("test", previousOwner, new BigDecimal("100.00"), "fund", previousOwner, null, null);
        // Warm the cache for the previous owner.
        ledgerService.vaultWithdraw("test", previousOwner, new BigDecimal("1.00"), "warm", previousOwner, null, null);
        int accountId = accountService.getPersonalAccountId(previousOwner);
        BigDecimal before = accountMapper.readBalance(accountId).getBalance();

        changeOwner(accountId, newOwner);

        // The previous owner now resolves to a fresh account of their own, not the moved one.
        try {
            ledgerService.vaultWithdraw("test", previousOwner, new BigDecimal("5.00"), "x", previousOwner, null, null);
        } catch (RuntimeException expectedInsufficientFunds) {
            // Whatever the previous owner's new account holds, the moved account is untouched.
        }
        assertThat(accountMapper.readBalance(accountId).getBalance()).isEqualByComparingTo(before);
        assertThat(accountService.findPersonalAccountId(previousOwner)).isNotEqualTo(Integer.valueOf(accountId));
        assertThat(accountService.findPersonalAccountId(newOwner)).isEqualTo(accountId);
    }

    @Test
    void findPersonalAccountId_afterOwnerChange_doesNotReturnTheMovedAccount() throws Exception {
        UUID previousOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();
        int accountId = accountService.getOrCreatePersonalAccountId(previousOwner);
        assertThat(accountService.findPersonalAccountId(previousOwner)).isEqualTo(accountId);

        changeOwner(accountId, newOwner);

        assertThat(accountService.findPersonalAccountId(previousOwner)).isNull();
        assertThat(accountService.findPersonalAccountId(newOwner)).isEqualTo(accountId);
    }

    private void changeOwner(int accountId, UUID newOwner) throws Exception {
        ByteBuffer bytes = ByteBuffer.allocate(16);
        bytes.putLong(newOwner.getMostSignificantBits()).putLong(newOwner.getLeastSignificantBits());
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps =
                        c.prepareStatement("UPDATE accounts SET owner_uuid_bin = ? WHERE account_id = ?")) {
            ps.setBytes(1, bytes.array());
            ps.setInt(2, accountId);
            ps.executeUpdate();
        }
    }
}
