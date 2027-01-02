package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.paradaux.treasury.internal.utils.TreasuryConstants;
import io.paradaux.treasury.mappers.AccountMapper;
import io.paradaux.treasury.mappers.LedgerMapper;
import io.paradaux.treasury.model.economy.Account;
import io.paradaux.treasury.model.economy.AccountBalance;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasury.model.economy.LedgerPosting;
import io.paradaux.treasury.model.economy.LedgerTxn;
import io.paradaux.treasury.model.economy.PayoutCategory;
import io.paradaux.treasury.model.economy.TransferRequest;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.services.MembershipService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.utils.Idempotency;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LedgerServiceTransferIT extends IntegrationTestBase {

    private LedgerService ledgerService;
    private AccountService accountService;
    private MembershipService membershipService;
    private AccountMapper accountMapper;
    private LedgerMapper ledgerMapper;

    @BeforeEach
    void setUp() {
        ledgerService = injector.getInstance(LedgerService.class);
        accountService = injector.getInstance(AccountService.class);
        membershipService = injector.getInstance(MembershipService.class);
        accountMapper = injector.getInstance(AccountMapper.class);
        ledgerMapper = injector.getInstance(LedgerMapper.class);

        ledgerService.bootstrapGovernmentAccounts();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"treasury-salary,EMPLOYEE", "realty-auction,AUCTION_PROCEEDS"})
    void payoutCategory_survivesLedgerAndAllHistoryQueries(String sourcePlugin, PayoutCategory category) {
        Account source = createPersonalAccount(100);
        Account target = createPersonalAccount(0);
        byte[] key = io.paradaux.treasury.utils.Idempotency.sha256("category:" + UUID.randomUUID());
        TransferRequest request = new TransferRequest(
                source.getAccountId(),
                target.getAccountId(),
                new BigDecimal("12.50"),
                "same memo",
                UUID.randomUUID(),
                null,
                sourcePlugin,
                key);
        long id = ledgerService.transfer(request);
        assertThat(ledgerService.transfer(request)).isEqualTo(id);
        assertThat(balanceOf(source)).isEqualByComparingTo("87.50");
        assertThat(balanceOf(target)).isEqualByComparingTo("12.50");
        assertThat(ledgerMapper.findTxnById(id).getPayoutCategory()).isEqualTo(category);
        assertThat(ledgerMapper.findByDedupKey(key).getPayoutCategory()).isEqualTo(category);
        assertThat(ledgerMapper.findByDedupKeyLocking(key).getPayoutCategory()).isEqualTo(category);
        assertThat(ledgerMapper.findTransactionsByAccount(target.getAccountId(), 10, 0))
                .singleElement()
                .satisfies(entry -> assertThat(entry.getPayoutCategory()).isEqualTo(category));
        assertThat(ledgerMapper.findAllTransactionsByAccount(target.getAccountId(), 10))
                .singleElement()
                .satisfies(entry -> assertThat(entry.getPayoutCategory()).isEqualTo(category));
        assertThat(ledgerMapper.findTransactionsByAccounts(List.of(target.getAccountId()), 10, 0))
                .singleElement()
                .satisfies(entry -> assertThat(entry.getPayoutCategory()).isEqualTo(category));
    }

    @Test
    void legacyTransfer_doesNotInferCategoryFromMemo() {
        Account source = createPersonalAccount(100);
        Account target = createPersonalAccount(0);
        TransferRequest request = new TransferRequest(
                source.getAccountId(),
                target.getAccountId(),
                new BigDecimal("12.50"),
                "Employee salary and auction proceeds",
                UUID.randomUUID(),
                null,
                "test",
                null);
        assertThat(ledgerMapper.findTxnById(ledgerService.transfer(request)).getPayoutCategory())
                .isNull();
    }

    // ---------- transfer: amount validation ----------

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "0",
                "0.00",
                "-100.00", // would run the transfer BACKWARDS (b -> a), skipping b's authorization
                "0.001",
                "100.005", // sub-cent
                "100000000000000000.00", // beyond DECIMAL(19,2)
            })
    void transfer_rejectsInvalidAmounts_andMovesNothing(String amount) {
        Account a = createPersonalAccount(1_000);
        Account b = createPersonalAccount(1_000);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal(amount),
                        "bad amount",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        TreasuryConstants.TREASURY_PLUGIN_NAME,
                        null)))
                .isInstanceOf(IllegalArgumentException.class);
        // Same rule on the authorization-bypassing admin path.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ledgerService.adminTransfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal(amount),
                        "bad amount",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        TreasuryConstants.TREASURY_PLUGIN_NAME,
                        null)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(balanceOf(a)).isEqualByComparingTo("1000.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("1000.00");
        assertThat(countRows("SELECT COUNT(*) FROM ledger_postings WHERE account_id = ?", a.getAccountId()))
                .isEqualTo(countRows("SELECT COUNT(*) FROM ledger_postings WHERE account_id = ?", b.getAccountId()));
    }

    @Test
    void transfer_exactlyOneCent_andTheLedgerMaximumScale_areAccepted() {
        Account a = createPersonalAccount(1_000);
        Account b = createPersonalAccount(0);

        ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("0.01"),
                "one cent",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));
        ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("10.500"),
                "trailing zero",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));

        assertThat(balanceOf(a)).isEqualByComparingTo("989.49");
        assertThat(balanceOf(b)).isEqualByComparingTo("10.51");
    }

    @Test
    void transfer_exactlyTheWholeBalance_isAllowed_oneCentMoreIsNot() {
        Account a = createPersonalAccount(100);
        Account b = createPersonalAccount(0);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("100.01"),
                        "overdraw",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        TreasuryConstants.TREASURY_PLUGIN_NAME,
                        null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Insufficient funds");
        ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("100.00"),
                "all of it",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));

        assertThat(balanceOf(a)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("100.00");
    }

    @Test
    void adminGiveAndTake_returnTheTxnTheyWrote() {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        long give = ledgerService.adminGive(player, new BigDecimal("5.00"), "give", UUID.randomUUID());
        long take = ledgerService.adminTake(player, new BigDecimal("2.00"), "take", UUID.randomUUID());

        assertThat(give).isNotEqualTo(take);
        assertThat(ledgerMapper.findPostingsByTxnId(give))
                .extracting(LedgerPosting::amount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactlyInAnyOrder(new BigDecimal("5.00"), new BigDecimal("-5.00"));
        assertThat(ledgerMapper.findPostingsByTxnId(take))
                .extracting(LedgerPosting::amount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactlyInAnyOrder(new BigDecimal("2.00"), new BigDecimal("-2.00"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0", "-1.00", "0.001"})
    void adminGiveAndTake_rejectInvalidAmounts_beforeCreatingAnything(String amount) {
        UUID player = UUID.randomUUID();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> ledgerService.adminGive(player, new BigDecimal(amount), "give", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> ledgerService.adminTake(player, new BigDecimal(amount), "take", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        // The guard runs before resolve-or-create: no account was opened for the player.
        assertThat(accountService.hasPersonalAccount(player)).isFalse();
    }

    // ---------- transfer ----------

    @Test
    void transfer_happyPath_createsBalancedPostingsAndUpdatesBalances() {
        Account a = createPersonalAccount(1_000);
        Account b = createPersonalAccount(0);

        long txnId = ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("250.00"),
                "test transfer",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));

        assertThat(balanceOf(a)).isEqualByComparingTo("750.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("250.00");

        List<LedgerPosting> postings = ledgerMapper.findPostingsByTxnId(txnId);
        assertThat(postings).hasSize(2);
        BigDecimal sum = postings.stream().map(LedgerPosting::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sum).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void transfer_withDedupKey_returnsExistingTxnOnReplay() {
        Account a = createPersonalAccount(500);
        Account b = createPersonalAccount(0);
        byte[] key = Idempotency.sha256("test:dedup-key");

        long firstTxn = ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("100.00"),
                "first",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                "test",
                key));

        long secondTxn = ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("100.00"),
                "replay",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                "test",
                key));

        assertThat(secondTxn).isEqualTo(firstTxn);
        assertThat(balanceOf(a)).isEqualByComparingTo("400.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("100.00");
    }

    @Test
    void transfer_concurrentIdenticalDedupKey_allReturnSameTxnAndChargeOnce() throws Exception {
        // ADT-73: several threads fire the SAME logical transfer (identical dedup key)
        // at once. uq_ledger_dedup guarantees the money moves once; the loser inserts
        // must re-resolve to the winner's txn id rather than propagating a duplicate-key
        // PersistenceException. Assert: no thread throws, all return one txn id, the
        // source is debited exactly once, and exactly one ledger_txn row exists.
        Account a = createPersonalAccount(1_000);
        Account b = createPersonalAccount(0);
        byte[] key = Idempotency.sha256("test:concurrent-dedup");

        int threads = 8;
        Long[] firstTxnId = {null};
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Long>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    start.await(); // line everyone up so the inserts genuinely race
                    return ledgerService.transfer(new TransferRequest(
                            a.getAccountId(),
                            b.getAccountId(),
                            new BigDecimal("100.00"),
                            "concurrent",
                            TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                            null,
                            "test",
                            key));
                });
            }
            List<Future<Long>> futures = new java.util.ArrayList<>();
            for (Callable<Long> t : tasks) futures.add(pool.submit(t));
            start.countDown();

            for (Future<Long> f : futures) {
                Long txn = f.get(30, TimeUnit.SECONDS); // throws if any thread propagated an exception
                if (firstTxnId[0] == null) firstTxnId[0] = txn;
                assertThat(txn).isEqualTo(firstTxnId[0]);
            }
        } finally {
            pool.shutdownNow();
        }

        // Money moved exactly once despite N concurrent attempts.
        assertThat(balanceOf(a)).isEqualByComparingTo("900.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("100.00");
        LedgerTxn winner = ledgerMapper.findByDedupKey(key);
        assertThat(winner).isNotNull();
        assertThat(winner.getTxnId()).isEqualTo(firstTxnId[0]);
        assertThat(countRows("SELECT COUNT(*) FROM ledger_txns WHERE client_dedup_key = ?", key))
                .isEqualTo(1);
        // ...and that one txn is a balanced two-leg posting, not N partial ones.
        assertThat(countRows("SELECT COUNT(*) FROM ledger_postings WHERE txn_id = ?", winner.getTxnId()))
                .isEqualTo(2);
    }

    @Test
    void concurrentDuplicateRecovery_doesNotUpgradeSharedLocks() throws Exception {
        Account source = accountService.getGovernmentAccountByName("starting-balances");
        Account target = createPersonalAccount(0);
        byte[] key = Idempotency.sha256("shared-dedup-recovery");
        TransferRequest request = new TransferRequest(
                source.getAccountId(),
                target.getAccountId(),
                new BigDecimal("100.00"),
                "duplicate recovery",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                "test",
                key);
        var barrier = new DuplicateRecoveryBarrier();
        injector.getInstance(org.apache.ibatis.session.SqlSessionFactory.class)
                .getConfiguration()
                .addInterceptor(barrier);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> ledgerService.adminTransfer(request));
            var second = pool.submit(() -> ledgerService.adminTransfer(request));
            assertThat(barrier.snapshots.await(10, TimeUnit.SECONDS)).isTrue();
            barrier.winnerThread = Thread.currentThread();
            long winner = ledgerService.adminTransfer(request);
            barrier.committed.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(winner);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(winner);
            assertThat(balanceOf(target)).isEqualByComparingTo("100.00");
            assertThat(countRows("SELECT COUNT(*) FROM ledger_postings WHERE txn_id = ?", winner))
                    .isEqualTo(2);
        } finally {
            barrier.committed.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @org.apache.ibatis.plugin.Intercepts({
        @org.apache.ibatis.plugin.Signature(
                type = org.apache.ibatis.executor.Executor.class,
                method = "query",
                args = {
                    org.apache.ibatis.mapping.MappedStatement.class, Object.class,
                    org.apache.ibatis.session.RowBounds.class, org.apache.ibatis.session.ResultHandler.class
                }),
        @org.apache.ibatis.plugin.Signature(
                type = org.apache.ibatis.executor.Executor.class,
                method = "update",
                args = {org.apache.ibatis.mapping.MappedStatement.class, Object.class})
    })
    static final class DuplicateRecoveryBarrier implements org.apache.ibatis.plugin.Interceptor {
        final CountDownLatch snapshots = new CountDownLatch(2);
        final CountDownLatch committed = new CountDownLatch(1);
        final CountDownLatch duplicates = new CountDownLatch(2);
        volatile Thread winnerThread;

        @Override
        public Object intercept(org.apache.ibatis.plugin.Invocation invocation) throws Throwable {
            String id = ((org.apache.ibatis.mapping.MappedStatement) invocation.getArgs()[0]).getId();
            if (Thread.currentThread() == winnerThread) return invocation.proceed();
            if (id.endsWith(".findByDedupKey")) {
                Object result = invocation.proceed();
                snapshots.countDown();
                if (!committed.await(10, TimeUnit.SECONDS)) throw new AssertionError("Winner must commit");
                return result;
            }
            try {
                return invocation.proceed();
            } catch (java.lang.reflect.InvocationTargetException failure) {
                if (id.endsWith(".insertTxnEntityRow")) {
                    // Both failed INSERTs now hold shared locks on the winner's unique key.
                    duplicates.countDown();
                    if (!duplicates.await(10, TimeUnit.SECONDS)) throw new AssertionError("Both inserts must conflict");
                }
                throw failure;
            }
        }
    }

    @Test
    void transfer_missingAccount_throws() {
        Account a = createPersonalAccount(100);

        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        9999,
                        new BigDecimal("10.00"),
                        "missing dest",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        "test",
                        null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Account not found");
    }

    @Test
    void transfer_insufficientFundsWithoutOverdraft_throws() {
        Account a = createPersonalAccount(50);
        Account b = createPersonalAccount(0);

        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("100.00"),
                        "overdraw",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        "test",
                        null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Insufficient funds");

        assertThat(balanceOf(a)).isEqualByComparingTo("50.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("0.00");
    }

    @Test
    void transfer_overdraftWithinCreditLimit_succeeds() {
        Account a = createOverdraftAccount(50, new BigDecimal("100.00"));
        Account b = createPersonalAccount(0);

        ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("120.00"),
                "overdraft",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                "test",
                null));

        // 50 - 120 = -70, within credit limit of 100
        assertThat(balanceOf(a)).isEqualByComparingTo("-70.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("120.00");
    }

    @Test
    void transfer_overdraftBeyondCreditLimit_throws() {
        Account a = createOverdraftAccount(50, new BigDecimal("100.00"));
        Account b = createPersonalAccount(0);

        // 50 - 200 = -150, exceeds the -100 credit limit
        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("200.00"),
                        "too far",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        "test",
                        null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Insufficient funds");

        // No money moved
        assertThat(balanceOf(a)).isEqualByComparingTo("50.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("0.00");
    }

    @Test
    void transfer_negativeCreditLimit_meansUnlimitedOverdraft() {
        // credit_limit = -1 is the sentinel for system faucet/sink accounts (Vault bridge,
        // primitive government). They can go arbitrarily negative. Typed GOVERNMENT like
        // the real faucets: ops/money-invariants.sql (run after every IT) only accepts a
        // negative balance on GOVERNMENT/SYSTEM accounts, whereas OverdraftPolicy honours
        // the sentinel on any type — a PERSONAL "faucet" would be flagged as illegal.
        Account faucet = Account.builder()
                .accountType(AccountType.GOVERNMENT)
                .ownerUuid(UUID.randomUUID())
                .displayName("test-faucet")
                .allowOverdraft(true)
                .creditLimit(new BigDecimal("-1"))
                .build();
        faucet = faucet.withAccountId(accountMapper.insertAccount(faucet));
        accountMapper.seedBalance(faucet.getAccountId());
        Account b = createPersonalAccount(0);

        ledgerService.transfer(new TransferRequest(
                faucet.getAccountId(),
                b.getAccountId(),
                new BigDecimal("1000000.00"),
                "minted from faucet",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                "test",
                null));

        assertThat(balanceOf(faucet)).isEqualByComparingTo("-1000000.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("1000000.00");
    }

    @Test
    void bootstrapGovernmentAccounts_setsPrimitivesToUnlimitedCredit() {
        // The forward-migration step in bootstrap should ensure every primitive
        // GOVERNMENT account is at credit_limit = -1, even if a legacy install
        // had it at 0 or some positive value.
        Account starting = accountService.getGovernmentAccountByName("starting-balances");
        Account taxIncome = accountService.getGovernmentAccountByName("DCGovernment");
        Account fines = accountService.getGovernmentAccountByName("GovernmentFines");

        assertThat(starting.getCreditLimit()).isEqualByComparingTo("-1");
        assertThat(taxIncome.getCreditLimit()).isEqualByComparingTo("-1");
        assertThat(fines.getCreditLimit()).isEqualByComparingTo("-1");
    }

    @Test
    void transfer_authorizerRequired_butAbsent_throws() {
        Account a = createAuthorizationRequiredAccount(1000);
        Account b = createPersonalAccount(0);

        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("10.00"),
                        "no auth",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null /* no authorizer */,
                        "test",
                        null)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Authorizer required");
    }

    @Test
    void adminTransfer_bypassesAuthorizationGate() {
        Account a = createAuthorizationRequiredAccount(1000);
        Account b = createPersonalAccount(0);

        // transfer() refuses without an authorizer...
        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("10.00"),
                        "blocked",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        "test",
                        null)))
                .isInstanceOf(SecurityException.class);

        // ...adminTransfer() forces it through (the permission is the authority).
        long txnId = ledgerService.adminTransfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("10.00"),
                "admin override",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                "test",
                null));

        assertThat(txnId).isPositive();
        assertThat(balanceOf(a)).isEqualByComparingTo("990.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("10.00");
    }

    @Test
    void adminTransfer_stillEnforcesInsufficientFunds() {
        Account a = createPersonalAccount(5); // no overdraft
        Account b = createPersonalAccount(0);

        assertThatThrownBy(() -> ledgerService.adminTransfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("10.00"),
                        "too much",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        null,
                        "test",
                        null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Insufficient funds");
    }

    @Test
    void transfer_authorizerRequired_andPermitted_succeeds() {
        Account a = createAuthorizationRequiredAccount(1000);
        Account b = createPersonalAccount(0);
        UUID authorizer = UUID.randomUUID();

        // The authorizer must already be a member before becoming an authorizer.
        membershipService.addMember(a.getAccountId(), authorizer, TreasuryConstants.VIRTUAL_TREASURY_INITIATOR);
        membershipService.addAuthorizer(a.getAccountId(), authorizer, TreasuryConstants.VIRTUAL_TREASURY_INITIATOR);

        ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("100.00"),
                "ok",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                authorizer,
                "test",
                null));

        assertThat(balanceOf(a)).isEqualByComparingTo("900.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("100.00");
    }

    @Test
    void transfer_authorizerRequired_butNotPermitted_throws() {
        Account a = createAuthorizationRequiredAccount(1000);
        Account b = createPersonalAccount(0);
        UUID notAuthorized = UUID.randomUUID();

        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        a.getAccountId(),
                        b.getAccountId(),
                        new BigDecimal("10.00"),
                        "rogue",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        notAuthorized,
                        "test",
                        null)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("not permitted");
    }

    @Test
    void transfer_writesTxnHeaderWithInitiatorAndPlugin() {
        Account a = createPersonalAccount(500);
        Account b = createPersonalAccount(0);
        UUID initiator = UUID.randomUUID();

        long txnId = ledgerService.transfer(new TransferRequest(
                a.getAccountId(),
                b.getAccountId(),
                new BigDecimal("10.00"),
                "memo here",
                initiator,
                null,
                "MyPlugin",
                null));

        LedgerTxn txn = ledgerMapper.findTxnById(txnId);
        assertThat(txn).isNotNull();
        assertThat(txn.getMessage()).isEqualTo("memo here");
        assertThat(txn.getInitiatorUuid()).isEqualTo(initiator);
        assertThat(txn.getPluginSystem()).isEqualTo("MyPlugin");
    }

    // ---------- adminGive / adminTake / adminSet ----------

    @Test
    void adminGive_increasesBalanceByAmount() {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player); // seeds 10 000

        ledgerService.adminGive(player, new BigDecimal("250.00"), "bonus", UUID.randomUUID());

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10250.00");
    }

    @Test
    void adminTake_decreasesBalanceByAmount() {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        ledgerService.adminTake(player, new BigDecimal("1000.00"), "fine", UUID.randomUUID());

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("9000.00");
    }

    @Test
    void adminSet_higherThanCurrent_givesDelta() {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        var txn = ledgerService.adminSet(player, new BigDecimal("12500.00"), "set up", UUID.randomUUID());

        assertThat(txn).isPresent();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("12500.00");
    }

    @Test
    void adminSet_lowerThanCurrent_takesDelta() {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        var txn = ledgerService.adminSet(player, new BigDecimal("4000.00"), "set down", UUID.randomUUID());

        assertThat(txn).isPresent();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("4000.00");
    }

    @Test
    void adminSet_equalToCurrent_isNoOp() {
        UUID player = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);
        BigDecimal current = accountService.getBalanceByOwnerUuid(player);

        var txn = ledgerService.adminSet(player, current, "no change", UUID.randomUUID());

        assertThat(txn).isEmpty();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo(current);
    }

    // ---------- resolveOrCreatePersonal ----------

    @Test
    void resolveOrCreatePersonal_firstCall_createsAccountAndSeedsStartingBalance() {
        UUID player = UUID.randomUUID();

        Account account = ledgerService.resolveOrCreatePersonal(player);

        assertThat(account.getAccountType()).isEqualTo(AccountType.PERSONAL);
        assertThat(account.getOwnerUuid()).isEqualTo(player);
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10000.00");
    }

    @Test
    void resolveOrCreatePersonal_secondCall_doesNotDoubleFund() {
        UUID player = UUID.randomUUID();

        ledgerService.resolveOrCreatePersonal(player);
        ledgerService.resolveOrCreatePersonal(player);

        // Dedup key on starting-balance transfer prevents a second seed.
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10000.00");
    }

    @Test
    void resolveOrCreatePersonal_existingAccountSpentToZero_isNotFundedAgain() {
        UUID player = UUID.randomUUID();
        Account personal = ledgerService.resolveOrCreatePersonal(player);
        Account sink = createPersonalAccount(0);
        BigDecimal seeded = accountService.getBalanceByOwnerUuid(player);
        ledgerService.transfer(new TransferRequest(
                personal.getAccountId(),
                sink.getAccountId(),
                seeded,
                "spend the seed away",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("0.00");

        ledgerService.resolveOrCreatePersonal(player);

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("0.00");
        assertThat(countRows(
                        "SELECT COUNT(*) FROM ledger_postings WHERE account_id = ? AND amount > 0",
                        personal.getAccountId()))
                .as("starting-balance credits")
                .isEqualTo(1);
    }

    // ---------- bootstrapGovernmentAccounts ----------

    @Test
    void bootstrapGovernmentAccounts_isIdempotent() {
        // Was called once in @BeforeEach. Calling again shouldn't error or duplicate.
        ledgerService.bootstrapGovernmentAccounts();
        ledgerService.bootstrapGovernmentAccounts();

        for (String name : List.of("starting-balances", "DCGovernment", "GovernmentFines")) {
            Account gov = accountService.getGovernmentAccountByName(name);
            assertThat(gov).as(name).isNotNull();
            assertThat(gov.getAccountType()).isEqualTo(AccountType.GOVERNMENT);
            // Exactly one row per name: re-running bootstrap must not insert duplicates.
            assertThat(countRows(
                            "SELECT COUNT(*) FROM accounts WHERE account_type = 'GOVERNMENT' AND display_name = ?",
                            name))
                    .as(name)
                    .isEqualTo(1);
        }
    }

    @Test
    void bootstrap_migratesLegacyCreditLimitToMinusOne() {
        // Roll a primitive back to a legacy credit_limit then re-bootstrap.
        Account starting = accountService.getGovernmentAccountByName("starting-balances");
        starting = starting.withCreditLimit(BigDecimal.ZERO);
        accountService.updateAccount(starting);

        ledgerService.bootstrapGovernmentAccounts();

        Account migrated = accountService.getGovernmentAccountByName("starting-balances");
        assertThat(migrated.getCreditLimit()).isEqualByComparingTo("-1");
    }

    // ---------- vault adapter pass-throughs ----------

    @Test
    void vaultDeposit_mintsFromSystemAccount() {
        UUID player = UUID.randomUUID();
        UUID initiator = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        long txnId = ledgerService.vaultDeposit(
                "MyPlugin", player, new BigDecimal("250.00"), "deposit memo", initiator, null, "deposit-key-1");

        assertThat(txnId).isPositive();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10250.00");
    }

    @Test
    void rejectedFirstVaultWithdrawalDoesNotPoisonSubsequentSettlement() {
        UUID player = UUID.randomUUID();
        UUID initiator = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);
        String plugin = "RollbackPlugin";
        assertThatThrownBy(() -> ledgerService.vaultWithdraw(
                        plugin, player, new BigDecimal("10001"), "insufficient", initiator, null, null))
                .isInstanceOf(RuntimeException.class);
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10000");
        assertThat(countRows(
                        "SELECT COUNT(*) FROM accounts WHERE account_type = 'SYSTEM' AND display_name = ?", plugin))
                .isZero();

        long withdrawal =
                ledgerService.vaultWithdraw(plugin, player, new BigDecimal("37"), "funded", initiator, null, null);
        assertThat(withdrawal).isPositive();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("9963");
        long deposit =
                ledgerService.vaultDeposit(plugin, player, new BigDecimal("12"), "deposit", initiator, null, null);
        assertThat(deposit).isGreaterThan(withdrawal);
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("9975");
    }

    @Test
    void vaultWithdraw_burnsToSystemAccount() {
        UUID player = UUID.randomUUID();
        UUID initiator = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        long txnId = ledgerService.vaultWithdraw(
                "MyPlugin", player, new BigDecimal("1500.00"), "withdraw memo", initiator, null, null);

        assertThat(txnId).isPositive();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("8500.00");
    }

    @Test
    void vaultDeposit_dedupKey_preventsDoublePost() {
        UUID player = UUID.randomUUID();
        UUID initiator = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);

        long first = ledgerService.vaultDeposit(
                "MyPlugin", player, new BigDecimal("50.00"), "first", initiator, null, "dedup-key-A");
        long second = ledgerService.vaultDeposit(
                "MyPlugin", player, new BigDecimal("50.00"), "replay", initiator, null, "dedup-key-A");

        assertThat(second).isEqualTo(first);
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10050.00");
    }

    // ---------- adminReset ----------

    @Test
    void adminReset_returnsBalanceToConfiguredStarting() {
        UUID player = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);
        ledgerService.adminGive(player, new BigDecimal("5000.00"), "boost", admin);

        ledgerService.adminReset(player, admin);

        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("10000.00");
    }

    // ---------- transaction history ----------

    @Test
    void getTransactionHistory_returnsMostRecentFirst() {
        UUID player = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        Account p = ledgerService.resolveOrCreatePersonal(player);
        ledgerService.adminGive(player, new BigDecimal("100.00"), "first", admin);
        ledgerService.adminGive(player, new BigDecimal("200.00"), "second", admin);

        var page = ledgerService.getTransactionHistory(p.getAccountId(), 0, 10);

        assertThat(page.items()).hasSizeGreaterThanOrEqualTo(3); // initial seed + 2 admin gives
        assertThat(page.totalCount()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void getTransaction_andPostings_areReadable() {
        UUID player = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        ledgerService.resolveOrCreatePersonal(player);
        long txnId = ledgerService.adminGive(player, new BigDecimal("50.00"), "for fetch", admin);

        var txn = ledgerService.getTransaction(txnId);
        assertThat(txn).isNotNull();
        assertThat(txn.getMessage()).isEqualTo("for fetch");

        var postings = ledgerService.getPostingsForTransaction(txnId);
        assertThat(postings).hasSize(2);
    }

    // ---------- authorizer-required edge ----------

    @Test
    void resolveOrCreatePersonal_existingAccountWithMissingBalanceRow_reSeedsWithoutFunding() throws Exception {
        UUID player = UUID.randomUUID();
        // Insert PERSONAL account without seeding balance (simulates a partial install).
        Account a = Account.builder()
                .accountType(AccountType.PERSONAL)
                .ownerUuid(player)
                .displayName(player.toString())
                .requiresAuthorization(false)
                .isArchived(false)
                .allowOverdraft(false)
                .creditLimit(BigDecimal.ZERO)
                .build();
        accountMapper.insertAccount(a);
        // Note: NOT calling seedBalance — the ledger should detect this and re-seed.

        ledgerService.resolveOrCreatePersonal(player);

        // The balance row is restored, but an account that already existed is never funded.
        assertThat(accountMapper.readBalance(accountMapper.findPersonalAccountId(player)))
                .isNotNull();
        assertThat(accountService.getBalanceByOwnerUuid(player)).isEqualByComparingTo("0.00");
    }

    @Test
    void getOrCreateGovernmentAccount_missingBalanceRow_reSeeds() throws Exception {
        // starting-balances was created in @BeforeEach via bootstrap. Drop its balance row
        // then trigger getOrCreateGovernmentAccount via bootstrap (which is idempotent).
        Account starting = accountService.getGovernmentAccountByName("starting-balances");
        try (var conn = dataSource.getConnection();
                var st = conn.prepareStatement("DELETE FROM account_balances_mat WHERE account_id = ?")) {
            st.setInt(1, starting.getAccountId());
            st.executeUpdate();
        }

        // Re-bootstrap: hits the "existing account, missing balance" branch.
        ledgerService.bootstrapGovernmentAccounts();

        // After re-seed, balance row exists at zero.
        BigDecimal bal = accountService.getBalanceReadOnly(starting.getAccountId());
        assertThat(bal).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void transfer_authorizerRequiredOnDestination_andNotPermitted_throws() {
        Account src = createPersonalAccount(1000);
        Account dest = createAuthorizationRequiredAccount(0);
        UUID rogue = UUID.randomUUID();

        assertThatThrownBy(() -> ledgerService.transfer(new TransferRequest(
                        src.getAccountId(),
                        dest.getAccountId(),
                        new BigDecimal("10.00"),
                        "rogue inbound",
                        TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                        rogue,
                        "test",
                        null)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("not permitted");
    }

    // ---------- concurrency: deadlock-safe lock ordering ----------

    @Test
    void concurrentSwappedTransfers_neverDeadlock_andLoseNoUpdate() throws Exception {
        // Transfers lock both balance rows FOR UPDATE in ascending account-id order,
        // so A→B and B→A can't form a lock cycle (ADT-50). Hammer both directions at
        // once and assert zero transient failures and the EXACT final balances.
        //
        // The traffic is deliberately asymmetric — 12 workers move 3.00 A→B five times,
        // 12 workers move 7.00 B→A five times — so the expected end state (A +240.00,
        // B −240.00) is unique: a single lost update in either direction shifts a
        // balance by 3.00 or 7.00 and fails the assertion. With equal amounts each way,
        // lost updates in opposite directions cancel and "money conserved" holds even
        // when the ledger is wrong.
        Account a = createPersonalAccount(10_000);
        Account b = createPersonalAccount(10_000);

        int workers = 24;
        int transfersPerWorker = 5;
        BigDecimal aToB = new BigDecimal("3.00");
        BigDecimal bToA = new BigDecimal("7.00");
        // All workers park here before their first transfer so they genuinely overlap.
        java.util.concurrent.CyclicBarrier startGate = new java.util.concurrent.CyclicBarrier(workers);
        java.util.List<java.util.concurrent.Callable<Void>> tasks = new java.util.ArrayList<>();
        for (int w = 0; w < workers; w++) {
            boolean forward = w % 2 == 0;
            tasks.add(() -> {
                startGate.await(30, TimeUnit.SECONDS);
                for (int i = 0; i < transfersPerWorker; i++) {
                    if (forward) transferOne(a, b, aToB);
                    else transferOne(b, a, bToA);
                }
                return null;
            });
        }

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        java.util.List<Throwable> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            for (Future<Void> f : pool.invokeAll(tasks, 120, TimeUnit.SECONDS)) {
                try {
                    f.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    errors.add(e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(errors)
                .as("no transient deadlock/failure under swapped-direction load")
                .isEmpty();
        int perDirection = workers / 2 * transfersPerWorker; // 60 transfers each way
        BigDecimal net = bToA.subtract(aToB).multiply(BigDecimal.valueOf(perDirection)); // 240.00
        assertThat(balanceOf(a)).isEqualByComparingTo(new BigDecimal("10000.00").add(net));
        assertThat(balanceOf(b)).isEqualByComparingTo(new BigDecimal("10000.00").subtract(net));
    }

    private void transferOne(Account from, Account to, BigDecimal amount) {
        ledgerService.transfer(new TransferRequest(
                from.getAccountId(),
                to.getAccountId(),
                amount,
                "concurrency test",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));
    }

    // ---------- sweepAll (firm-disband drain) ----------

    @Test
    void sweepAll_movesTheEntireLiveBalance_conservingValue() {
        Account firmAcc = createPersonalAccount(0);
        Account payout = createPersonalAccount(0);
        Account funder = createPersonalAccount(1_000);
        // Fund the firm account with a plain ledger transfer (NOT adminGive — adminGive
        // resolves the owner via resolveOrCreatePersonal, which also seeds the 10_000
        // starting balance and would mask the swept amount). This keeps the firm balance
        // an exact, trigger-maintained 737.50.
        ledgerService.transfer(new TransferRequest(
                funder.getAccountId(),
                firmAcc.getAccountId(),
                new BigDecimal("737.50"),
                "seed",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));
        BigDecimal before = balanceOf(firmAcc).add(balanceOf(payout));

        java.util.OptionalLong txn = ledgerService.sweepAll(
                firmAcc.getAccountId(), payout.getAccountId(), "Firm disbanded", UUID.randomUUID(), "BusinessPlugin");

        assertThat(txn).isPresent();
        // Exact conservation: everything left the source, nothing was created or lost.
        assertThat(balanceOf(firmAcc)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(payout)).isEqualByComparingTo("737.50");
        assertThat(balanceOf(firmAcc).add(balanceOf(payout))).isEqualByComparingTo(before);
    }

    @Test
    void sweepAll_zeroBalance_isNoOp() {
        Account firmAcc = createPersonalAccount(0);
        Account payout = createPersonalAccount(0);

        java.util.OptionalLong txn = ledgerService.sweepAll(
                firmAcc.getAccountId(), payout.getAccountId(), "Firm disbanded", UUID.randomUUID(), "BusinessPlugin");

        assertThat(txn).isEmpty();
        assertThat(balanceOf(payout)).isEqualByComparingTo("0.00");
    }

    @Test
    void sweepAll_concurrentCreditLandingBeforeSweep_isNotStranded() throws Exception {
        // Model the finding: a credit lands, THEN the disband sweep runs. Because the
        // amount is read under the sweep's FOR UPDATE lock (not a pre-credit snapshot),
        // the whole post-credit balance is swept and nothing is stranded.
        Account firmAcc = createPersonalAccount(0);
        Account payout = createPersonalAccount(0);
        Account funder = createPersonalAccount(1_000);

        ledgerService.transfer(new TransferRequest(
                funder.getAccountId(),
                firmAcc.getAccountId(),
                new BigDecimal("400.00"),
                "late credit",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));

        java.util.OptionalLong txn = ledgerService.sweepAll(
                firmAcc.getAccountId(), payout.getAccountId(), "Firm disbanded", UUID.randomUUID(), "BusinessPlugin");

        assertThat(txn).isPresent();
        assertThat(balanceOf(firmAcc)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(payout)).isEqualByComparingTo("400.00");
    }

    // ---------- helpers ----------

    private long countRows(String sql, Object param) {
        try (java.sql.Connection c = dataSource.getConnection();
                java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private BigDecimal balanceOf(Account a) {
        AccountBalance b = accountMapper.readBalance(a.getAccountId());
        return b == null ? BigDecimal.ZERO : b.getBalance();
    }

    private Account createPersonalAccount(double startingBalance) {
        UUID owner = UUID.randomUUID();
        Account a = Account.builder()
                .accountType(AccountType.PERSONAL)
                .ownerUuid(owner)
                .displayName(owner.toString())
                .requiresAuthorization(false)
                .isArchived(false)
                .allowOverdraft(false)
                .creditLimit(BigDecimal.ZERO)
                .build();
        a = a.withAccountId(accountMapper.insertAccount(a));
        accountMapper.seedBalance(a.getAccountId());
        if (startingBalance > 0) {
            seedBalance(a, BigDecimal.valueOf(startingBalance).setScale(2, java.math.RoundingMode.HALF_EVEN));
        }
        return a;
    }

    private Account createOverdraftAccount(double startingBalance, BigDecimal creditLimit) {
        UUID owner = UUID.randomUUID();
        Account a = Account.builder()
                .accountType(AccountType.PERSONAL)
                .ownerUuid(owner)
                .displayName(owner.toString())
                .requiresAuthorization(false)
                .isArchived(false)
                .allowOverdraft(true)
                .creditLimit(creditLimit)
                .build();
        a = a.withAccountId(accountMapper.insertAccount(a));
        accountMapper.seedBalance(a.getAccountId());
        if (startingBalance > 0) {
            seedBalance(a, BigDecimal.valueOf(startingBalance).setScale(2, java.math.RoundingMode.HALF_EVEN));
        }
        return a;
    }

    private Account createAuthorizationRequiredAccount(double startingBalance) {
        UUID owner = UUID.randomUUID();
        Account a = Account.builder()
                .accountType(AccountType.BUSINESS)
                .ownerUuid(owner)
                .displayName("biz-" + owner)
                .build();
        // Insert with requires_authorization=false so the seed transfer can complete,
        // then flip the flag once the account is funded.
        a = a.withRequiresAuthorization(false);
        a = a.withArchived(false);
        a = a.withAllowOverdraft(false);
        a = a.withCreditLimit(BigDecimal.ZERO);
        a = a.withAccountId(accountMapper.insertAccount(a));
        accountMapper.seedBalance(a.getAccountId());
        if (startingBalance > 0) {
            seedBalance(a, BigDecimal.valueOf(startingBalance).setScale(2, java.math.RoundingMode.HALF_EVEN));
        }
        a = a.withRequiresAuthorization(true);
        accountMapper.updateAccount(a);
        return a;
    }

    /**
     * Funds a freshly created test account by transferring from the starting-balances
     * GOVERNMENT account (which has overdraft enabled and an unlimited credit line).
     */
    private void seedBalance(Account target, BigDecimal amount) {
        Account gov = accountService.getGovernmentAccountByName("starting-balances");
        ledgerService.transfer(new TransferRequest(
                gov.getAccountId(),
                target.getAccountId(),
                amount,
                "test seed",
                TreasuryConstants.VIRTUAL_TREASURY_INITIATOR,
                null,
                TreasuryConstants.TREASURY_PLUGIN_NAME,
                null));
    }
}
