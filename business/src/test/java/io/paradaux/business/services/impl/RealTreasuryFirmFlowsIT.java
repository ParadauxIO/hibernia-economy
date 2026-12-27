package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.paradaux.business.Business;
import io.paradaux.business.chat.FirmChatService;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.BalanceTaxConfiguration;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmAreaShopService;
import io.paradaux.business.services.FirmBalanceTaxService.BalanceTaxCycleResult;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmPropertyService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.testsupport.IntegrationTestBase;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.ExceedsLimitException;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.event.TaxCycleEvent;
import io.paradaux.treasury.internal.api.TreasuryApiImpl;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountMember;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.model.tax.TaxCycleType;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.TestServicesModule;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.guice.MyBatisModule;

/**
 * Business money flows run against the REAL Treasury — {@link TreasuryApiImpl} with
 * its production services, mappers and balance triggers, wired exactly as Treasury's
 * own ITs wire it — on the shared test database, instead of the Mockito
 * {@code TreasuryApi} the unit tests use. Business and Treasury get separate Guice
 * injectors and MyBatis environments over one DataSource, as the two plugins do on a
 * server. The harness's post-test ledger invariant check covers every test here.
 *
 * <p>What a stub can't show and these do: the account firm creation opens really is a
 * BUSINESS account the proprietor can access and authorise; deposits/withdrawals
 * move real balances and an overdraw is refused with nothing moved; firm-to-firm
 * payments and the weekly corporate balance tax settle to the cent and the tax is
 * idempotent per period through Treasury's dedup keys.
 */
class RealTreasuryFirmFlowsIT extends IntegrationTestBase {

    private TreasuryApi treasury;
    private LedgerService ledger;
    private FirmServiceImpl firms;
    private FirmTransactionServiceImpl transactions;
    private FirmAccountService accounts;
    private final FirmConfiguration firmConfig = mock(FirmConfiguration.class);

    @BeforeEach
    void wire() {
        Injector treasuryInjector = Guice.createInjector(
                new io.paradaux.treasury.guice.DatabaseModule(dataSource), new TestServicesModule());
        ledger = treasuryInjector.getInstance(LedgerService.class);
        ledger.bootstrapGovernmentAccounts();
        treasury = org.mockito.Mockito.spy(treasuryInjector.getInstance(TreasuryApiImpl.class));

        Injector business = Guice.createInjector(
                new MyBatisModule() {
                    @Override
                    protected void initialize() {
                        environmentId("real-treasury-test");
                        bindTransactionFactoryType(JdbcTransactionFactory.class);
                        addMapperClass(FirmMapper.class);
                        addMapperClass(io.paradaux.business.mappers.FirmStaffMapper.class);
                        addMapperClass(FirmAccountsMapper.class);
                        addMapperClass(FirmRoleMapper.class);
                        addMapperClass(FirmRequestMapper.class);
                        addMapperClass(io.paradaux.business.mappers.DirectDebitMapper.class);
                    }
                },
                new AbstractModule() {
                    @Override
                    protected void configure() {
                        bind(DataSource.class).toInstance(dataSource);
                        bind(TreasuryApi.class).toInstance(treasury);
                        bind(io.paradaux.treasury.api.FeatureFlagApi.class)
                                .toInstance(io.paradaux.treasury.api.FeatureFlagApi.DISABLED);
                        bind(io.paradaux.business.services.FirmService.class).to(FirmServiceImpl.class);
                        bind(FirmConfiguration.class).toInstance(firmConfig);
                        bind(FirmStaffService.class).toInstance(mock(FirmStaffService.class));
                        bind(FirmAccountService.class).to(FirmAccountServiceImpl.class);
                        bind(FirmAreaShopService.class).toInstance(mock(FirmAreaShopService.class));
                        bind(FirmChatService.class).toInstance(mock(FirmChatService.class));
                        bind(io.paradaux.business.threading.BusinessMessages.class)
                                .toInstance(mock(io.paradaux.business.threading.BusinessMessages.class));
                        bind(FirmPlayerService.class).toInstance(mock(FirmPlayerService.class));
                    }
                });
        firms = business.getInstance(FirmServiceImpl.class);
        transactions = business.getInstance(FirmTransactionServiceImpl.class);
        accounts = business.getInstance(FirmAccountService.class);
    }

    @Test
    void sweepFindsDriftWithBatchReadsAndRepairsOnlyDriftedAccounts() {
        UUID owner = UUID.randomUUID();
        UUID clerk = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        Firm firm = firms.createFirm("Batchco", owner);
        Firm steady = firms.createFirm("Steadyco", UUID.randomUUID());
        int account = firm.getDefaultAccountId();
        int steadyAccount = steady.getDefaultAccountId();
        FirmRoleMapper roleMapper = mapper(FirmRoleMapper.class);
        roleMapper.insertRole(new io.paradaux.business.internal.model.FirmRole(firm.getFirmId(), "Clerk", 50));
        roleMapper.addRolePermission(new io.paradaux.business.internal.model.FirmRolePermission(
                firm.getFirmId(), "Clerk", io.paradaux.business.model.RolePermission.FINANCIAL));
        mapper(io.paradaux.business.mappers.FirmStaffMapper.class)
                .insertEmployment(firm.getFirmId(), clerk.toString(), "Clerk", owner.toString());

        // The clerk was hired behind the service's back: the batch check spots the drift.
        accounts.reconcileLinkedAccounts();
        assertThat(treasury.getMembers(account))
                .extracting(AccountMember::getMemberUuid)
                .containsExactlyInAnyOrder(owner, clerk);
        assertThat(treasury.getAuthorizers(account))
                .extracting(AccountMember::getMemberUuid)
                .containsExactly(owner);

        // In sync: no per-account reads or writes, for either firm.
        org.mockito.Mockito.clearInvocations(treasury);
        accounts.reconcileLinkedAccounts();
        for (int id : List.of(account, steadyAccount)) {
            org.mockito.Mockito.verify(treasury, org.mockito.Mockito.never()).getAccountById(id);
            org.mockito.Mockito.verify(treasury, org.mockito.Mockito.never()).getMembers(id);
            org.mockito.Mockito.verify(treasury, org.mockito.Mockito.never()).getAuthorizers(id);
            org.mockito.Mockito.verify(treasury, org.mockito.Mockito.never())
                    .removeMember(org.mockito.ArgumentMatchers.eq(id), any());
        }

        // A stray grant made directly in Treasury is found and removed; the steady firm is untouched.
        treasury.addMember(account, stranger, owner);
        org.mockito.Mockito.clearInvocations(treasury);
        accounts.reconcileLinkedAccounts();
        assertThat(treasury.getMembers(account))
                .extracting(AccountMember::getMemberUuid)
                .containsExactlyInAnyOrder(owner, clerk);
        org.mockito.Mockito.verify(treasury).removeMember(account, stranger);
        org.mockito.Mockito.verify(treasury, org.mockito.Mockito.never()).getMembers(steadyAccount);
    }

    @Test
    void failedSecondAccountKeepsCommittedHandoverAndRecoveryFinishesIt() {
        UUID oldOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();
        Firm firm = firms.createFirm("Recovery", oldOwner);
        Account extra = treasury.createAccount(AccountType.BUSINESS, oldOwner, "Second");
        mapper(FirmAccountsMapper.class).insertFirmAccount(firm.getFirmId(), extra.getAccountId());
        var reassignments = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
                    if (reassignments.incrementAndGet() == 2) {
                        throw new IllegalStateException("Treasury unavailable");
                    }
                    return call.callRealMethod();
                })
                .when(treasury)
                .reassignOwner(anyInt(), any());

        assertThatThrownBy(() -> firms.adminSetProprietor("Recovery", newOwner, UUID.randomUUID()))
                .isInstanceOf(BadCommandException.class)
                .hasMessageContaining("ownership changed");
        sqlSession.clearCache();
        assertThat(mapper(FirmMapper.class).getFirmById(firm.getFirmId()).getProprietorUuid())
                .isEqualToIgnoringCase(newOwner.toString());
        assertThat(List.of(firm.getDefaultAccountId(), extra.getAccountId()))
                .extracting(id -> treasury.getAccountById(id).getOwnerUuid())
                .containsExactlyInAnyOrder(oldOwner, newOwner);

        accounts.reconcileLinkedAccounts();
        for (int accountId : List.of(firm.getDefaultAccountId(), extra.getAccountId())) {
            assertThat(treasury.getAccountById(accountId).getOwnerUuid()).isEqualTo(newOwner);
            assertThat(treasury.canAccessAccount(oldOwner, accountId)).isFalse();
            assertThat(treasury.canAccessAccount(newOwner, accountId)).isTrue();
        }
    }

    @Test
    void adminTransferMovesAllAccountsAndRevokesBothStaleOwnerRoles() {
        UUID oldOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();
        UUID employee = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        Firm firm = firms.createFirm("Handover", oldOwner);
        mapper(FirmAccountsMapper.class).setShopAlias(firm.getFirmId(), firm.getDefaultAccountId(), "handover");
        Account extra = treasury.createAccount(AccountType.BUSINESS, oldOwner, "Second");
        mapper(FirmAccountsMapper.class).insertFirmAccount(firm.getFirmId(), extra.getAccountId());
        var staff = mapper(io.paradaux.business.mappers.FirmStaffMapper.class);
        staff.insertEmployment(firm.getFirmId(), oldOwner.toString(), "Manager", admin.toString());
        staff.insertEmployment(firm.getFirmId(), newOwner.toString(), "Manager", admin.toString());
        staff.insertEmployment(firm.getFirmId(), employee.toString(), "Manager", admin.toString());
        for (int accountId : List.of(firm.getDefaultAccountId(), extra.getAccountId())) {
            treasury.addMember(accountId, oldOwner, oldOwner);
            treasury.addAuthorizer(accountId, oldOwner, oldOwner);
        }

        firms.adminSetProprietor("Handover", newOwner, admin);
        sqlSession.clearCache();
        assertThat(mapper(FirmMapper.class).getFirmById(firm.getFirmId()).getProprietorUuid())
                .isEqualToIgnoringCase(newOwner.toString());
        assertThat(staff.isEmployedBy(firm.getFirmId(), newOwner.toString())).isFalse();
        assertThat(staff.isEmployedBy(firm.getFirmId(), oldOwner.toString())).isFalse();
        assertThat(staff.isEmployedBy(firm.getFirmId(), employee.toString())).isTrue();
        assertThat(mapper(FirmAccountsMapper.class).resolveShopAlias("handover"))
                .isEqualTo(firm.getDefaultAccountId());
        for (int accountId : List.of(firm.getDefaultAccountId(), extra.getAccountId())) {
            assertThat(treasury.getAccountById(accountId).getOwnerUuid()).isEqualTo(newOwner);
            assertThat(treasury.canAccessAccount(oldOwner, accountId)).isFalse();
            assertThat(treasury.canAccessAccount(newOwner, accountId)).isTrue();
            assertThat(treasury.getAuthorizers(accountId))
                    .extracting(AccountMember::getMemberUuid)
                    .contains(newOwner)
                    .doesNotContain(oldOwner, employee);
            assertThat(treasury.getMembers(accountId))
                    .extracting(AccountMember::getMemberUuid)
                    .contains(newOwner, employee)
                    .doesNotContain(oldOwner);
        }
    }

    @Test
    void createFirm_opensARealBusinessAccount_theProprietorCanAccessAndAuthorise() {
        UUID owner = UUID.randomUUID();

        Firm firm = firms.createFirm("Acme", owner);

        Account account = treasury.getAccountById(firm.getDefaultAccountId());
        assertThat(account).isNotNull();
        assertThat(account.getAccountType()).isEqualTo(AccountType.BUSINESS);
        assertThat(account.getOwnerUuid()).isEqualTo(owner);
        assertThat(treasury.getBalanceByAccountId(account.getAccountId())).isEqualByComparingTo("0");
        assertThat(treasury.canAccessAccount(owner, account.getAccountId())).isTrue();
        assertThat(treasury.getAuthorizers(account.getAccountId()))
                .extracting(AccountMember::getMemberUuid)
                .contains(owner);
        assertThat(mapper(FirmAccountsMapper.class).isFirmAccount(firm.getFirmId(), account.getAccountId()))
                .isTrue();
    }

    @Test
    void depositAndWithdraw_moveRealMoney_andAnOverdrawMovesNothing() {
        UUID owner = UUID.randomUUID();
        Firm firm = firms.createFirm("Acme", owner);
        int firmAccount = firm.getDefaultAccountId();
        int personal = treasury.resolveOrCreatePersonal(owner).getAccountId(); // 10 000 starting balance

        transactions.deposit(firm.getFirmId(), owner, new BigDecimal("2500.00"));
        transactions.withdraw(firm.getFirmId(), owner, new BigDecimal("1000.25"));

        assertThat(treasury.getBalanceByAccountId(firmAccount)).isEqualByComparingTo("1499.75");
        assertThat(treasury.getBalanceByAccountId(personal)).isEqualByComparingTo("8500.25");

        assertThatThrownBy(() -> transactions.withdraw(firm.getFirmId(), owner, new BigDecimal("1499.76")))
                .isInstanceOf(ExceedsLimitException.class);
        assertThatThrownBy(() -> transactions.deposit(firm.getFirmId(), owner, new BigDecimal("8500.26")))
                .isInstanceOf(ExceedsLimitException.class);
        assertThatThrownBy(() -> transactions.deposit(firm.getFirmId(), owner, BigDecimal.ZERO))
                .isInstanceOf(BadCommandException.class);
        assertThat(treasury.getBalanceByAccountId(firmAccount)).isEqualByComparingTo("1499.75");
        assertThat(treasury.getBalanceByAccountId(personal)).isEqualByComparingTo("8500.25");
    }

    @Test
    void payFirm_movesMoneyBetweenFirms_andRefusesAnOverdraw() {
        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        Firm payer = firms.createFirm("Payer", alice);
        Firm payee = firms.createFirm("Payee", bob);
        transactions.deposit(payer.getFirmId(), alice, new BigDecimal("300.00"));

        transactions.payFirm(payer.getFirmId(), payee.getFirmId(), alice, new BigDecimal("120.50"), "invoice 7");

        assertThat(treasury.getBalanceByAccountId(payer.getDefaultAccountId())).isEqualByComparingTo("179.50");
        assertThat(treasury.getBalanceByAccountId(payee.getDefaultAccountId())).isEqualByComparingTo("120.50");
        assertThatThrownBy(() ->
                        transactions.payFirm(payer.getFirmId(), payee.getFirmId(), alice, new BigDecimal("179.51")))
                .isInstanceOf(ExceedsLimitException.class);
        assertThat(treasury.getBalanceByAccountId(payer.getDefaultAccountId())).isEqualByComparingTo("179.50");
    }

    @Test
    void payAccount_settlesGovernmentAndNumberedPaymentsWithoutUsingPersonalFunds() {
        UUID owner = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        Firm firm = firms.createFirm("Acme", owner);
        Firm other = firms.createFirm("Other", recipient);
        Account reserve = treasury.createAccount(AccountType.BUSINESS, recipient, "Reserve");
        mapper(FirmAccountsMapper.class).insertFirmAccount(other.getFirmId(), reserve.getAccountId());
        Account government = treasury.getGovernmentAccountByName("DCGovernment");
        BigDecimal before = treasury.getBalanceByAccountId(government.getAccountId());
        transactions.deposit(firm.getFirmId(), owner, new BigDecimal("100.00"));
        int personal = treasury.resolveOrCreatePersonal(owner).getAccountId();
        BigDecimal personalBefore = treasury.getBalanceByAccountId(personal);

        transactions.payAccount(firm.getFirmId(), null, government, owner, new BigDecimal("25.75"), "permit");
        transactions.payAccount(
                firm.getFirmId(),
                firm.getDefaultAccountId(),
                treasury.getAccountById(reserve.getAccountId()),
                owner,
                new BigDecimal("50.00"),
                null);

        assertThat(treasury.getBalanceByAccountId(government.getAccountId()))
                .isEqualByComparingTo(before.add(new BigDecimal("25.75")));
        assertThat(treasury.getBalanceByAccountId(reserve.getAccountId())).isEqualByComparingTo("50.00");
        assertThat(treasury.getBalanceByAccountId(other.getDefaultAccountId())).isEqualByComparingTo("0");
        assertThat(treasury.getBalanceByAccountId(firm.getDefaultAccountId())).isEqualByComparingTo("24.25");
        assertThat(treasury.getBalanceByAccountId(personal)).isEqualByComparingTo(personalBefore);
    }

    @Test
    void accountTransfer_movesOnlyFirmBalances_andRecordsMemo() {
        UUID owner = UUID.randomUUID();
        Firm firm = firms.createFirm("Acme", owner);
        int source = firm.getDefaultAccountId();
        int reserve =
                treasury.createAccount(AccountType.BUSINESS, owner, "Reserve").getAccountId();
        mapper(FirmAccountsMapper.class).insertFirmAccount(firm.getFirmId(), reserve);
        transactions.deposit(firm.getFirmId(), owner, new BigDecimal("300.00"));
        int personal = treasury.resolveOrCreatePersonal(owner).getAccountId();
        BigDecimal personalBefore = treasury.getBalanceByAccountId(personal);

        transactions.transferBetweenAccounts(
                firm.getFirmId(), source, reserve, owner, new BigDecimal("120.50"), "  July   reserve  ");

        assertThat(treasury.getBalanceByAccountId(source)).isEqualByComparingTo("179.50");
        assertThat(treasury.getBalanceByAccountId(reserve)).isEqualByComparingTo("120.50");
        assertThat(treasury.getBalanceByAccountId(personal)).isEqualByComparingTo(personalBefore);
        assertThat(treasury.getTransactionHistory(reserve, 0, 10).items())
                .singleElement()
                .satisfies(entry -> {
                    assertThat(entry.getAmount()).isEqualByComparingTo("120.50");
                    assertThat(entry.getMessage()).isEqualTo("Business account transfer: July reserve");
                });

        assertThatThrownBy(() -> transactions.transferBetweenAccounts(
                        firm.getFirmId(), source, reserve, owner, new BigDecimal("179.51"), null))
                .isInstanceOf(ExceedsLimitException.class);
        assertThatThrownBy(() -> transactions.transferBetweenAccounts(
                        firm.getFirmId(), source, reserve, UUID.randomUUID(), BigDecimal.ONE, null))
                .isInstanceOf(io.paradaux.hibernia.framework.exceptions.NoPermissionException.class);
        assertThatThrownBy(() -> transactions.transferBetweenAccounts(
                        firm.getFirmId(), source, source, owner, BigDecimal.ONE, null))
                .isInstanceOf(BadCommandException.class);
        assertThatThrownBy(() -> transactions.transferBetweenAccounts(
                        firm.getFirmId(), source, reserve, owner, BigDecimal.ZERO, null))
                .isInstanceOf(BadCommandException.class);
        Firm other = firms.createFirm("Other", owner);
        assertThatThrownBy(() -> transactions.transferBetweenAccounts(
                        firm.getFirmId(), source, other.getDefaultAccountId(), owner, BigDecimal.ONE, null))
                .isInstanceOf(BadCommandException.class);
        assertThat(treasury.getBalanceByAccountId(source)).isEqualByComparingTo("179.50");
        assertThat(treasury.getBalanceByAccountId(reserve)).isEqualByComparingTo("120.50");
        assertThat(treasury.getBalanceByAccountId(other.getDefaultAccountId())).isEqualByComparingTo("0");
        assertThat(treasury.getBalanceByAccountId(personal)).isEqualByComparingTo(personalBefore);
        assertThat(treasury.getTransactionHistory(reserve, 0, 10).items()).hasSize(1);
    }

    @Test
    void weeklyBalanceTax_collectsExactlyTheFirmTotal_andIsIdempotentPerPeriod() {
        UUID owner = UUID.randomUUID();
        Firm firm = firms.createFirm("Taxed", owner);
        int main = firm.getDefaultAccountId();
        int second = treasury.createAccount(AccountType.BUSINESS, owner, "Taxed Reserve")
                .getAccountId();
        mapper(FirmAccountsMapper.class).insertFirmAccount(firm.getFirmId(), second);
        transactions.deposit(firm.getFirmId(), owner, new BigDecimal("50.00"));
        int personal = treasury.resolveOrCreatePersonal(owner).getAccountId();
        treasury.transfer(new io.paradaux.treasury.model.economy.TransferRequest(
                personal, second, new BigDecimal("101.00"), "fund reserve", owner, null, "test", null));
        int government = treasury.getGovernmentAccountByName("DCGovernment").getAccountId();
        BigDecimal govBefore = treasury.getBalanceByAccountId(government);

        // 151.00 total at 3.33% → 5.0283 → 5.03, split 50/101 by largest remainder:
        // quotas 166.56c / 336.44c → floors 166 + 336 = 502, the spare cent goes to .56.
        FirmBalanceTaxServiceImpl tax = balanceTax(firm, List.of(main, second), new BigDecimal("0.0333"));
        TaxCycleEvent cycle =
                new TaxCycleEvent(TaxCycleType.WEEKLY, Instant.parse("2026-10-12T00:00:00Z"), treasury.getTaxApi());

        BalanceTaxCycleResult first = tax.runWeeklyCycle(cycle);

        assertThat(first).isEqualTo(new BalanceTaxCycleResult(2, 0, 0));
        assertThat(treasury.getBalanceByAccountId(main)).isEqualByComparingTo("48.33");
        assertThat(treasury.getBalanceByAccountId(second)).isEqualByComparingTo("97.64");
        assertThat(treasury.getBalanceByAccountId(government).subtract(govBefore))
                .isEqualByComparingTo("5.03");

        // Same period again (a retried/duplicated cycle): Treasury's dedup keys make it a
        // no-op — reported as collected, but no money moves a second time.
        tax.runWeeklyCycle(cycle);
        assertThat(treasury.getBalanceByAccountId(main)).isEqualByComparingTo("48.33");
        assertThat(treasury.getBalanceByAccountId(second)).isEqualByComparingTo("97.64");
        assertThat(treasury.getBalanceByAccountId(government).subtract(govBefore))
                .isEqualByComparingTo("5.03");
    }

    private FirmBalanceTaxServiceImpl balanceTax(Firm firm, List<Integer> accountIds, BigDecimal rate) {
        BalanceTaxConfiguration config = mock(BalanceTaxConfiguration.class);
        when(config.getBracket(any()))
                .thenReturn(new io.paradaux.common.BalanceTaxBrackets.Bracket(BigDecimal.ZERO, null, rate));
        when(config.getGovernmentAccount()).thenReturn("DCGovernment");
        io.paradaux.business.services.FirmService firmService = mock(io.paradaux.business.services.FirmService.class);
        when(firmService.listAllActiveFirms()).thenReturn(List.of(firm));
        FirmPropertyService properties = mock(FirmPropertyService.class);
        when(properties.getBoolean(anyInt(), anyString())).thenReturn(Optional.empty());
        FirmAccountService accounts = mock(FirmAccountService.class);
        when(accounts.listAccountIds(firm.getFirmId())).thenReturn(accountIds);
        Business plugin = mock(Business.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("real-treasury-it"));
        return new FirmBalanceTaxServiceImpl(config, firmService, properties, accounts, treasury, plugin);
    }
}
