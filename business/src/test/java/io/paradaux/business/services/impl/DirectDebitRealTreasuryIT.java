package io.paradaux.business.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.paradaux.business.chat.FirmChatService;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.config.FirmConfiguration;
import io.paradaux.business.internal.model.directdebit.CollectionStatus;
import io.paradaux.business.internal.model.directdebit.DirectDebitCollection;
import io.paradaux.business.internal.model.directdebit.DirectDebitKind;
import io.paradaux.business.internal.model.directdebit.DirectDebitMandate;
import io.paradaux.business.internal.model.directdebit.DirectDebitPeriod;
import io.paradaux.business.internal.model.directdebit.DirectDebitStatus;
import io.paradaux.business.mappers.DirectDebitMapper;
import io.paradaux.business.mappers.FirmAccountsMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmRoleMapper;
import io.paradaux.business.services.DirectDebitService;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmAreaShopService;
import io.paradaux.business.services.FirmNotificationService;
import io.paradaux.business.services.FirmPlayerService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.business.testsupport.IntegrationTestBase;
import io.paradaux.business.threading.BusinessMessages;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.ExceedsLimitException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.internal.api.TreasuryApiImpl;
import io.paradaux.treasury.model.economy.TransferRequest;
import io.paradaux.treasury.services.LedgerService;
import io.paradaux.treasury.testsupport.TestServicesModule;
import io.paradaux.treasury.utils.Idempotency;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.guice.MyBatisModule;

/**
 * Direct debits (PAR-557) against the real Treasury ledger and the migrated
 * schema: money moves only under an accepted mandate, the per-period cap holds
 * under concurrent charges, recurring mandates collect once per period and back
 * off then suspend when the customer can't pay, and a reservation left by a crash
 * is settled without debiting twice. Players start with 10 000.
 */
class DirectDebitRealTreasuryIT extends IntegrationTestBase {

    private static final BigDecimal START = new BigDecimal("10000.00");

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-04T10:00:00Z")); // a Wednesday
    private final AtomicBoolean flagEnabled = new AtomicBoolean(true);

    private TreasuryApi treasury;
    private FirmServiceImpl firms;
    private DirectDebitMapper debitMapper;
    private DirectDebitStore store;
    private DirectDebitServiceImpl debits;

    @BeforeEach
    void wire() {
        Injector treasuryInjector = Guice.createInjector(
                new io.paradaux.treasury.guice.DatabaseModule(dataSource), new TestServicesModule());
        treasuryInjector.getInstance(LedgerService.class).bootstrapGovernmentAccounts();
        treasury = treasuryInjector.getInstance(TreasuryApiImpl.class);

        Injector business = Guice.createInjector(
                new MyBatisModule() {
                    @Override
                    protected void initialize() {
                        environmentId("direct-debit-test");
                        bindTransactionFactoryType(JdbcTransactionFactory.class);
                        addMapperClass(FirmMapper.class);
                        addMapperClass(io.paradaux.business.mappers.FirmStaffMapper.class);
                        addMapperClass(FirmAccountsMapper.class);
                        addMapperClass(FirmRoleMapper.class);
                        addMapperClass(FirmRequestMapper.class);
                        addMapperClass(DirectDebitMapper.class);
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
                        bind(FirmConfiguration.class).toInstance(mock(FirmConfiguration.class));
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
        debitMapper = business.getInstance(DirectDebitMapper.class);
        store = business.getInstance(DirectDebitStore.class);
        debits = new DirectDebitServiceImpl(
                debitMapper,
                store,
                business.getInstance(FirmAccountsMapper.class),
                firms,
                business.getInstance(FirmPlayerService.class),
                mock(FirmNotificationService.class),
                treasury,
                key -> DirectDebitService.FEATURE_FLAG.equals(key) && flagEnabled.get(),
                mock(BusinessMessages.class),
                clock);
    }

    @Test
    void onDemandCharges_moveMoney_andStopAtThePeriodCap() {
        Fixture f = fixture("Gym");
        DirectDebitMandate m = activeOnDemand(f, "100.00");

        debits.charge(f.firm.getFirmId(), m.getMandateId(), f.owner, new BigDecimal("60.00"), "visit 1");
        assertThatThrownBy(() ->
                        debits.charge(f.firm.getFirmId(), m.getMandateId(), f.owner, new BigDecimal("40.01"), null))
                .isInstanceOf(ExceedsLimitException.class);
        DirectDebitService.Charge second =
                debits.charge(f.firm.getFirmId(), m.getMandateId(), f.owner, new BigDecimal("40.00"), null);

        assertThat(second.remainingThisPeriod()).isEqualByComparingTo("0");
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("100.00")));
        assertThat(treasury.getBalanceByAccountId(f.firm.getDefaultAccountId())).isEqualByComparingTo("100.00");
        // The customer is recorded as the authorizer, tagged with the debit source.
        var txn = treasury.getTransaction(second.txnId());
        assertThat(txn.getAuthorizerUuid()).isEqualTo(f.payer);
        assertThat(txn.getPluginSystem()).isEqualTo(DirectDebitService.PLUGIN_SYSTEM);

        // A new week resets the cap.
        clock.advance(Duration.ofDays(5)); // Monday
        debits.charge(f.firm.getFirmId(), m.getMandateId(), f.owner, new BigDecimal("100.00"), null);
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("200.00")));
    }

    @Test
    void heldMandateCanBeRevokedButCannotBeResumedOrCharged() throws Exception {
        Fixture f = fixture("Club");
        long id = activeOnDemand(f, "100.00").getMandateId();
        try (var connection = dataSource.getConnection();
                var statement = connection.prepareStatement(
                        "UPDATE direct_debit_mandate SET status='HELD' WHERE mandate_id=?")) {
            statement.setLong(1, id);
            assertThat(statement.executeUpdate()).isOne();
        }
        assertThatThrownBy(() -> debits.resume(id, f.payer)).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> debits.charge(f.firm.getFirmId(), id, f.owner, BigDecimal.ONE, null))
                .isInstanceOf(ConflictException.class);
        assertThat(debits.revoke(id, f.payer).getStatus()).isEqualTo(DirectDebitStatus.CANCELLED);
        assertThat(payerBalance(f)).isEqualByComparingTo(START);
    }

    @Test
    void concurrentCharges_neverExceedTheCap() throws Exception {
        Fixture f = fixture("Arcade");
        DirectDebitMandate m = activeOnDemand(f, "100.00");

        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                try {
                    debits.charge(f.firm.getFirmId(), m.getMandateId(), f.owner, new BigDecimal("30.00"), null);
                    return true;
                } catch (ExceedsLimitException e) {
                    return false;
                }
            }));
        }
        start.countDown();
        int succeeded = 0;
        for (Future<Boolean> r : results) if (r.get(60, TimeUnit.SECONDS)) succeeded++;
        pool.shutdown();

        assertThat(succeeded).isEqualTo(3);
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("90.00")));
    }

    @Test
    void onlyThePayerAnswers_andOnlyActiveOnDemandMandatesOfTheFirmCanBeCharged() {
        Fixture f = fixture("Bakery");
        DirectDebitMandate pending = debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.ON_DEMAND,
                DirectDebitPeriod.WEEKLY,
                new BigDecimal("50"),
                "Bread");
        long id = pending.getMandateId();

        assertThatThrownBy(() -> debits.accept(id, f.owner)).isInstanceOf(NoPermissionException.class);
        assertThatThrownBy(() -> debits.charge(f.firm.getFirmId(), id, f.owner, BigDecimal.ONE, null))
                .isInstanceOf(ConflictException.class);
        // Only one open proposal per firm and customer.
        assertThatThrownBy(() -> debits.propose(
                        f.firm.getFirmId(),
                        f.owner,
                        f.payer,
                        DirectDebitKind.ON_DEMAND,
                        DirectDebitPeriod.WEEKLY,
                        new BigDecimal("50"),
                        "Bread"))
                .isInstanceOf(ConflictException.class);

        debits.accept(id, f.payer);
        Firm other = firms.createFirm("Other", UUID.randomUUID());
        assertThatThrownBy(() -> debits.charge(other.getFirmId(), id, f.owner, BigDecimal.ONE, null))
                .isInstanceOf(NotFoundException.class);

        debits.revoke(id, f.payer);
        assertThatThrownBy(() -> debits.charge(f.firm.getFirmId(), id, f.owner, BigDecimal.ONE, null))
                .isInstanceOf(ConflictException.class);
        assertThat(payerBalance(f)).isEqualByComparingTo(START);

        DirectDebitMandate recurring = debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.RECURRING,
                DirectDebitPeriod.DAILY,
                new BigDecimal("5"),
                "Daily loaf");
        debits.accept(recurring.getMandateId(), f.payer);
        assertThatThrownBy(() ->
                        debits.charge(f.firm.getFirmId(), recurring.getMandateId(), f.owner, BigDecimal.ONE, null))
                .isInstanceOf(BadCommandException.class);
    }

    @Test
    void aFirmAccountThatRequiresAnAuthorizer_cannotReceiveDirectDebits() {
        Fixture f = fixture("Vault");
        treasury.updateAccount(
                treasury.getAccountById(f.firm.getDefaultAccountId()).withRequiresAuthorization(true));

        assertThatThrownBy(() -> debits.propose(
                        f.firm.getFirmId(),
                        f.owner,
                        f.payer,
                        DirectDebitKind.ON_DEMAND,
                        DirectDebitPeriod.WEEKLY,
                        new BigDecimal("50"),
                        "Storage"))
                .isInstanceOf(ConflictException.class)
                .hasMessage("business.debit.propose.payee-requires-authorization");
    }

    @Test
    void lapsedProposals_expire_andCannotBeAccepted() {
        Fixture f = fixture("Florist");
        DirectDebitMandate m = debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.ON_DEMAND,
                DirectDebitPeriod.MONTHLY,
                new BigDecimal("20"),
                "Flowers");
        clock.advance(DirectDebitServiceImpl.PROPOSAL_TTL.plusMinutes(1));

        assertThatThrownBy(() -> debits.accept(m.getMandateId(), f.payer)).isInstanceOf(ConflictException.class);
        assertThat(debits.runJob().expired()).isEqualTo(1);
        assertThat(debitMapper.findMandate(m.getMandateId()).getStatus()).isEqualTo(DirectDebitStatus.EXPIRED);
        // The firm can ask again.
        debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.ON_DEMAND,
                DirectDebitPeriod.MONTHLY,
                new BigDecimal("20"),
                "Flowers");
    }

    @Test
    void recurring_collectsOncePerPeriod() {
        Fixture f = fixture("Paper");
        DirectDebitMandate m = activeRecurring(f, DirectDebitPeriod.DAILY, "25.00");

        assertThat(debits.runJob().collected()).isEqualTo(1);
        clock.advance(Duration.ofHours(3));
        assertThat(debits.runJob().collected()).isZero();
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("25.00")));
        assertThat(debitMapper.findMandate(m.getMandateId()).getNextDueAt())
                .isEqualTo(clock.utcNow().toLocalDate().plusDays(1).atStartOfDay());

        clock.advance(Duration.ofDays(1));
        assertThat(debits.runJob().collected()).isEqualTo(1);
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("50.00")));
    }

    @Test
    void recurring_retriesWithinThePeriod_thenSuspendsAfterRepeatedMissedPeriods() {
        Fixture f = fixture("Yacht");
        // More than the customer has: every attempt fails.
        DirectDebitMandate m = activeRecurring(f, DirectDebitPeriod.DAILY, "20000.00");
        long id = m.getMandateId();

        for (int period = 1; period <= DirectDebitStore.MAX_MISSED_PERIODS; period++) {
            for (int attempt = 1; attempt <= DirectDebitStore.MAX_ATTEMPTS_PER_PERIOD; attempt++) {
                assertThat(debits.runJob().failed())
                        .as("period %d attempt %d", period, attempt)
                        .isEqualTo(1);
                clock.advance(DirectDebitStore.RETRY_DELAY);
            }
            // Out of attempts: nothing more this period.
            assertThat(debits.runJob().failed()).isZero();
            if (period < DirectDebitStore.MAX_MISSED_PERIODS) {
                assertThat(debitMapper.findMandate(id).getMissedPeriods()).isEqualTo(period);
                clock.set(clock.utcNow().toLocalDate().plusDays(1).atTime(1, 0));
            }
        }
        assertThat(debitMapper.findMandate(id).getStatus()).isEqualTo(DirectDebitStatus.SUSPENDED);
        assertThat(payerBalance(f)).isEqualByComparingTo(START);

        debits.resume(id, f.payer);
        DirectDebitMandate resumed = debitMapper.findMandate(id);
        assertThat(resumed.getStatus()).isEqualTo(DirectDebitStatus.ACTIVE);
        assertThat(resumed.getMissedPeriods()).isZero();
    }

    @Test
    void aReservationLeftByACrash_isSettledWithoutDebitingTwice() {
        Fixture f = fixture("Crash");
        DirectDebitMandate m = activeOnDemand(f, "100.00");

        // Crash after the transfer committed but before the collection was settled.
        var afterTransfer = store.reserveOnDemand(
                f.firm.getFirmId(),
                m.getMandateId(),
                f.owner.toString(),
                new BigDecimal("30.00"),
                null,
                clock.utcNow());
        long txn = treasury.transfer(transferFor(m, afterTransfer.collection(), f.owner));
        // Crash before the transfer ran.
        var beforeTransfer = store.reserveOnDemand(
                f.firm.getFirmId(),
                m.getMandateId(),
                f.owner.toString(),
                new BigDecimal("20.00"),
                null,
                clock.utcNow());

        clock.advance(Duration.ofMinutes(10));
        assertThat(debits.runJob().recovered()).isEqualTo(2);

        DirectDebitCollection first =
                debitMapper.findCollection(afterTransfer.collection().getCollectionId());
        DirectDebitCollection second =
                debitMapper.findCollection(beforeTransfer.collection().getCollectionId());
        assertThat(first.getStatus()).isEqualTo(CollectionStatus.COLLECTED);
        assertThat(first.getTxnId()).isEqualTo(txn);
        assertThat(second.getStatus()).isEqualTo(CollectionStatus.COLLECTED);
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("50.00")));
    }

    @Test
    void recoveryAfterTheFirmWasDisbanded_recordsAnExistingTransferAndFailsTheRest() {
        Fixture f = fixture("Gone");
        DirectDebitMandate m = activeOnDemand(f, "100.00");
        var done = store.reserveOnDemand(
                f.firm.getFirmId(),
                m.getMandateId(),
                f.owner.toString(),
                new BigDecimal("30.00"),
                null,
                clock.utcNow());
        long txn = treasury.transfer(transferFor(m, done.collection(), f.owner));
        var notDone = store.reserveOnDemand(
                f.firm.getFirmId(),
                m.getMandateId(),
                f.owner.toString(),
                new BigDecimal("20.00"),
                null,
                clock.utcNow());
        BigDecimal before = payerBalance(f);
        firms.disbandFirm(f.firm.getDisplayName(), f.owner);

        clock.advance(Duration.ofMinutes(10));
        assertThat(debits.runJob().recovered()).isEqualTo(2);

        var first = debitMapper.findCollection(done.collection().getCollectionId());
        var second = debitMapper.findCollection(notDone.collection().getCollectionId());
        assertThat(first.getStatus()).isEqualTo(CollectionStatus.COLLECTED);
        assertThat(first.getTxnId()).isEqualTo(txn);
        assertThat(second.getStatus()).isEqualTo(CollectionStatus.FAILED);
        assertThat(payerBalance(f)).isEqualByComparingTo(before);
    }

    @Test
    void recoveryOfACommittedDebitWithAnEmptyBalance_preservesThePeriodCap() {
        Fixture f = fixture("FinalPayment");
        DirectDebitMandate m = activeOnDemand(f, START.toPlainString());
        var reservation = store.reserveOnDemand(
                f.firm.getFirmId(), m.getMandateId(), f.owner.toString(), START, null, clock.utcNow());
        long txn = treasury.transfer(transferFor(m, reservation.collection(), f.owner));
        assertThat(payerBalance(f)).isZero();

        // Simulate a crash after the ledger commit, before Business records the receipt.
        clock.advance(Duration.ofMinutes(10));
        assertThat(debits.runJob().recovered()).isEqualTo(1);
        var receipt = debitMapper.findCollection(reservation.collection().getCollectionId());
        // Replenish the payer so an insufficient-funds exception cannot masquerade as a cap refusal.
        UUID donor = UUID.randomUUID();
        treasury.transfer(new TransferRequest(
                treasury.resolveOrCreatePersonal(donor).getAccountId(),
                m.getPayerAccountId(),
                BigDecimal.ONE,
                "Top up",
                donor,
                donor,
                null,
                null));
        assertThat(payerBalance(f)).isEqualByComparingTo(BigDecimal.ONE);
        assertThatThrownBy(() -> debits.charge(f.firm.getFirmId(), m.getMandateId(), f.owner, BigDecimal.ONE, null))
                .isInstanceOf(ExceedsLimitException.class);
        assertThat(receipt.getStatus()).isEqualTo(CollectionStatus.COLLECTED);
        assertThat(receipt.getTxnId()).isEqualTo(txn);
        assertThat(treasury.getBalanceByAccountId(m.getPayeeAccountId())).isEqualByComparingTo(START);
        assertThat(payerBalance(f)).isEqualByComparingTo(BigDecimal.ONE);
    }

    @Test
    void recoveryOfACommittedRecurringDebit_recordsTheReceiptAndSchedulesTheNextPeriod() {
        Fixture f = fixture("Monthly");
        var m = activeRecurring(f, DirectDebitPeriod.DAILY, START.toPlainString());
        var reservation =
                store.reserveRecurring(m.getMandateId(), clock.utcNow()).orElseThrow();
        long txn = treasury.transfer(transferFor(m, reservation.collection(), f.owner));
        clock.advance(Duration.ofMinutes(10));

        assertThat(debits.runJob().recovered()).isOne();
        var receipt = debitMapper.findCollection(reservation.collection().getCollectionId());
        assertThat(receipt.getStatus()).isEqualTo(CollectionStatus.COLLECTED);
        assertThat(receipt.getTxnId()).isEqualTo(txn);
        assertThat(debitMapper.findMandate(m.getMandateId()).getNextDueAt())
                .isEqualTo(clock.utcNow().toLocalDate().plusDays(1).atStartOfDay());
        assertThat(payerBalance(f)).isZero();
        assertThat(treasury.getBalanceByAccountId(m.getPayeeAccountId())).isEqualByComparingTo(START);
    }

    @Test
    void recoveryBeforeTheTransfer_stillRejectsInsufficientFunds() {
        Fixture f = fixture("Unfunded");
        var m = activeOnDemand(f, "20000.00");
        var reservation = store.reserveOnDemand(
                f.firm.getFirmId(),
                m.getMandateId(),
                f.owner.toString(),
                START.add(BigDecimal.ONE),
                null,
                clock.utcNow());
        clock.advance(Duration.ofMinutes(10));

        assertThat(debits.runJob().recovered()).isOne();
        var receipt = debitMapper.findCollection(reservation.collection().getCollectionId());
        assertThat(receipt.getStatus()).isEqualTo(CollectionStatus.FAILED);
        assertThat(receipt.getTxnId()).isNull();
        assertThat(payerBalance(f)).isEqualByComparingTo(START);
        assertThat(treasury.getBalanceByAccountId(m.getPayeeAccountId())).isZero();
    }

    @Test
    void whileTheFlagIsOff_nothingRuns() {
        Fixture f = fixture("Dormant");
        DirectDebitMandate m = activeRecurring(f, DirectDebitPeriod.DAILY, "10.00");
        flagEnabled.set(false);

        assertThat(debits.runJob().isEmpty()).isTrue();
        assertThatThrownBy(() -> debits.listForPayer(f.payer)).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> debits.revoke(m.getMandateId(), f.payer)).isInstanceOf(ConflictException.class);
        assertThat(payerBalance(f)).isEqualByComparingTo(START);
    }

    @Test
    void resumingAfterSeveralDays_collectsOnlyTheCurrentPeriodAndSettlesPendingWorkOnce() {
        Fixture f = fixture("Paused");
        var recurring = activeRecurring(f, DirectDebitPeriod.DAILY, "15.00");
        var onDemand = activeOnDemand(f, "30.00");
        var pending = store.reserveOnDemand(
                f.firm.getFirmId(), onDemand.getMandateId(), f.owner.toString(), BigDecimal.TEN, null, clock.utcNow());
        long id = pending.collection().getCollectionId();
        flagEnabled.set(false);
        clock.advance(Duration.ofDays(4));
        assertThat(debits.runJob().isEmpty()).isTrue();
        assertThat(debitMapper.findCollection(id).getStatus()).isEqualTo(CollectionStatus.RESERVED);
        assertThat(payerBalance(f)).isEqualByComparingTo(START);

        flagEnabled.set(true);
        var result = debits.runJob();
        assertThat(result.recovered()).isOne();
        assertThat(result.collected()).isOne();
        assertThat(debitMapper.findCollection(id).getStatus()).isEqualTo(CollectionStatus.COLLECTED);
        assertThat(debitMapper.findMandate(recurring.getMandateId()).getNextDueAt())
                .isEqualTo(clock.utcNow().toLocalDate().plusDays(1).atStartOfDay());
        assertThat(debits.runJob().isEmpty()).isTrue();
        assertThat(payerBalance(f)).isEqualByComparingTo(START.subtract(new BigDecimal("25.00")));
        assertThat(treasury.getBalanceByAccountId(f.firm.getDefaultAccountId())).isEqualByComparingTo("25.00");
    }

    // ---- Fixtures ----------------------------------------------------------------

    private record Fixture(Firm firm, UUID owner, UUID payer) {}

    private Fixture fixture(String name) {
        UUID owner = UUID.randomUUID();
        UUID payer = UUID.randomUUID();
        Firm firm = firms.createFirm(name, owner);
        treasury.resolveOrCreatePersonal(payer);
        return new Fixture(firm, owner, payer);
    }

    private DirectDebitMandate activeOnDemand(Fixture f, String cap) {
        DirectDebitMandate m = debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.ON_DEMAND,
                DirectDebitPeriod.WEEKLY,
                new BigDecimal(cap),
                "Membership");
        return debits.accept(m.getMandateId(), f.payer);
    }

    private DirectDebitMandate activeRecurring(Fixture f, DirectDebitPeriod period, String amount) {
        DirectDebitMandate m = debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.RECURRING,
                period,
                new BigDecimal(amount),
                "Subscription");
        return debits.accept(m.getMandateId(), f.payer);
    }

    /** The transfer the service would make for a collection (same dedup key). */
    private static TransferRequest transferFor(DirectDebitMandate m, DirectDebitCollection c, UUID initiator) {
        return new TransferRequest(
                m.getPayerAccountId(),
                m.getPayeeAccountId(),
                c.getAmount(),
                "Direct debit (crash simulation)",
                initiator,
                UUID.fromString(m.getPayerUuid()),
                DirectDebitService.PLUGIN_SYSTEM,
                Idempotency.sha256(DirectDebitService.PLUGIN_SYSTEM + ":" + c.getCollectionId()));
    }

    private BigDecimal payerBalance(Fixture f) {
        return treasury.getBalanceByOwnerUuid(f.payer);
    }

    /** A settable UTC clock. */
    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        void set(java.time.LocalDateTime utc) {
            now = utc.toInstant(ZoneOffset.UTC);
        }

        java.time.LocalDateTime utcNow() {
            return java.time.LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void queuedDepartmentChargeSettlesOnceWithPlayerAuthority() throws Exception {
        Fixture f = fixture("Transit");
        var m = debits.propose(
                f.firm.getFirmId(),
                f.owner,
                f.payer,
                DirectDebitKind.ON_DEMAND,
                DirectDebitPeriod.WEEKLY,
                new BigDecimal("25"),
                "Bus pass");
        int account;
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            try (var result =
                    statement.executeQuery("SELECT account_id FROM accounts WHERE account_type='GOVERNMENT' LIMIT 1")) {
                assertThat(result.next()).isTrue();
                account = result.getInt(1);
            }
            statement.executeUpdate("UPDATE direct_debit_mandate SET firm_id=NULL,payee_account_id=" + account
                    + " WHERE mandate_id=" + m.getMandateId());
        }
        var initial = treasury.getBalanceByAccountId(account);
        debits.accept(m.getMandateId(), f.payer);
        try (var connection = dataSource.getConnection();
                var statement = connection.prepareStatement("""
                INSERT INTO direct_debit_collection (mandate_id,period_start,amount,initiator_uuid_bin,created_at,updated_at,queued)
                SELECT mandate_id,'2026-11-02',15,proposed_by_uuid_bin,proposed_at,proposed_at,1
                FROM direct_debit_mandate WHERE mandate_id=?
                """)) {
            statement.setLong(1, m.getMandateId());
            statement.executeUpdate();
        }
        clock.advance(Duration.ofMinutes(10));
        assertThat(debits.runJob().collected()).isOne();
        assertThat(debits.runJob().isEmpty()).isTrue();
        assertThat(payerBalance(f)).isEqualByComparingTo("9985");
        assertThat(treasury.getBalanceByAccountId(account)).isEqualByComparingTo(initial.add(new BigDecimal("15")));
        debits.revoke(m.getMandateId(), f.payer);
    }
}
