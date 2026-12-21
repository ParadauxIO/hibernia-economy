package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.paradaux.treasuryrestapi.dto.TransferRequest;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class OversightIT extends EmbeddedDbIT {
    @Autowired
    OversightService admin;

    @Autowired
    TransferService transfers;

    @Autowired
    FeatureFlagService flags;

    private static final UUID OWNER = UUID.randomUUID();
    private static final VerifiedToken GOV = new VerifiedToken(7, OWNER, "GOVERNMENT", 1L, null);
    private static final VerifiedToken STAFF = new VerifiedToken(8, OWNER, "SERVICE", null, null);

    private void enable(String name) throws Exception {
        exec("INSERT INTO feature_flags(name,description,enabled) VALUES (?, 'test', 1)", ps -> ps.setString(1, name));
        long until = System.nanoTime() + 10_000_000_000L;
        while (!flags.isEnabled(name) && System.nanoTime() < until) Thread.sleep(25);
        assertThat(flags.isEnabled(name)).isTrue();
    }

    private void setupKey() throws Exception {
        enable("treasury.government_api_keys");
        insertAccount(1, "GOVERNMENT", OWNER, "Transport");
        insertAccount(2, "PERSONAL", null, "Recipient");
        seedBalance(1, "1000.00");
        seedBalance(2, "0.00");
        insertApiKey(
                7,
                "GOVERNMENT",
                OWNER,
                UUID.randomUUID().toString(),
                false,
                LocalDateTime.now(java.time.ZoneOffset.UTC).plusDays(1));
        exec("UPDATE api_keys SET account_id=1 WHERE key_id=7", ps -> {});
        var limits = new OversightService.Limits(0, "20.00", "30.00", "Test policy");
        assertThatThrownBy(() -> admin.limits(GOV, OWNER, 7, limits)).isInstanceOf(ApiException.class);
        admin.limits(STAFF, OWNER, 7, limits);
        assertThatThrownBy(() -> admin.limits(STAFF, OWNER, 7, limits)).isInstanceOf(ApiException.class);
        assertThat(rowCount("government_key_limit_change")).isOne();
    }

    private long pay(String amount, String id) {
        return transfers
                .transfer(GOV, new TransferRequest(null, 2L, amount, "test"), id)
                .txnId();
    }

    @Test
    void limitsSurviveRotationAndReplaysDoNotCountTwice() throws Exception {
        setupKey();
        assertThatThrownBy(() -> pay("20.01", "large")).isInstanceOf(ApiException.class);
        long txn = pay("20.00", "first");
        exec("UPDATE api_keys SET jwt_id=UUID() WHERE key_id=7", ps -> {});
        assertThat(rowCount("government_key_event")).isEqualTo(2);
        pay("10.00", "second");
        assertThat(pay("20.00", "first")).isEqualTo(txn);
        assertThatThrownBy(() -> pay("0.01", "over")).isInstanceOf(ApiException.class);
        assertThat(matBalance(1)).isEqualByComparingTo("970");
        assertThat(rowCount("government_key_payment")).isEqualTo(2);
        exec("UPDATE government_key_policy SET spent_day=UTC_DATE()-INTERVAL 1 DAY", ps -> {});
        pay("1.00", "tomorrow");
        assertThat(matBalance(2)).isEqualByComparingTo("31");
    }

    @Test
    void policyChangesPreserveSpendingAndDistinguishZeroFromUnlimited() throws Exception {
        setupKey();
        pay("15.00", "initial");
        admin.limits(STAFF, OWNER, 7, new OversightService.Limits(1, "", "15", "Reduce daily"));
        assertThatThrownBy(() -> pay("0.01", "daily")).isInstanceOf(ApiException.class);
        admin.limits(STAFF, OWNER, 7, new OversightService.Limits(2, "0", "", "Pause"));
        assertThatThrownBy(() -> pay("0.01", "paused")).isInstanceOf(ApiException.class);
        admin.limits(STAFF, OWNER, 7, new OversightService.Limits(3, "", "", "Lift limits"));
        pay("35", "unlimited");
        assertThat(matBalance(2)).isEqualByComparingTo("50");
        assertThat(rowCount("government_key_payment")).isEqualTo(2);
    }

    @Test
    void trackingFailureRollsBackLedgerAndAllowance() throws Exception {
        setupKey();
        exec(
                "CREATE TRIGGER reject_receipt BEFORE INSERT ON government_key_payment FOR EACH ROW "
                        + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='receipt unavailable'",
                ps -> {});
        try {
            assertThatThrownBy(() -> pay("20.00", "retry")).hasStackTraceContaining("receipt unavailable");
        } finally {
            exec("DROP TRIGGER reject_receipt", ps -> {});
        }
        assertThat(matBalance(1)).isEqualByComparingTo("1000");
        pay("20.00", "retry");
        assertThat(matBalance(2)).isEqualByComparingTo("20");
        assertThat(rowCount("government_key_payment")).isOne();
    }

    @Test
    void concurrentPaymentsCannotExceedTheDailyLimit() throws Exception {
        setupKey();
        try (var pool = Executors.newFixedThreadPool(6)) {
            var start = new CountDownLatch(1);
            var results = IntStream.range(0, 6)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();
                        try {
                            pay("10.00", "request-" + i);
                            return 1;
                        } catch (ApiException e) {
                            assertThat(e.getErrorCode()).isEqualTo("SPENDING_LIMIT_EXCEEDED");
                            return 0;
                        }
                    }))
                    .toList();
            start.countDown();
            int paid = 0;
            for (var result : results) paid += result.get();
            assertThat(paid).isEqualTo(3);
            assertThat(rowCount("government_key_payment")).isEqualTo(3);
            assertThat(matBalance(2)).isEqualByComparingTo("30");
        }
    }

    @Test
    void staffActionsRequireServiceScopeReasonAndCurrentState() throws Exception {
        enable("business.direct_debits");
        insertAccount(1, "BUSINESS", OWNER, "Shop");
        insertAccount(2, "PERSONAL", null, "Customer");
        insertFirm(1, "Shop");
        exec("""
                INSERT INTO direct_debit_mandate
                (mandate_id, firm_id, payee_account_id, payer_account_id, payer_uuid_bin, kind, period, cap,
                 reference, status, proposed_by_uuid_bin, proposed_at, expires_at)
                VALUES (1,1,1,2,UUID_TO_BIN(UUID()),'ON_DEMAND','DAILY',10,'Test','ACTIVE',UUID_TO_BIN(UUID()),NOW(),NOW())
                """, ps -> {});
        var hold = new OversightService.Intervention("ACTIVE", "HELD", "Dispute");
        assertThatThrownBy(() -> admin.intervene(GOV, OWNER, 1, hold)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() ->
                        admin.intervene(STAFF, OWNER, 1, new OversightService.Intervention("ACTIVE", "HELD", " ")))
                .isInstanceOf(ApiException.class);
        admin.intervene(STAFF, OWNER, 1, hold);
        assertThatThrownBy(() -> admin.intervene(STAFF, OWNER, 1, hold)).isInstanceOf(ApiException.class);
        admin.intervene(STAFF, OWNER, 1, new OversightService.Intervention("HELD", "ACTIVE", "Resolved"));
        admin.intervene(STAFF, OWNER, 1, new OversightService.Intervention("ACTIVE", "CANCELLED", "Customer request"));
        assertThatThrownBy(() -> admin.intervene(STAFF, OWNER, 1, hold)).isInstanceOf(ApiException.class);
        assertThat(rowCount("direct_debit_intervention")).isEqualTo(3);
    }

    @Autowired
    DirectDebitApi debits;

    @Autowired
    DepartmentService departments;

    @Autowired
    io.paradaux.treasuryrestapi.mapper.WebhookDeliveryMapper deliveries;

    private DirectDebitApi.Proposal request() {
        return new DirectDebitApi.Proposal(
                placeholderOwner(2), DirectDebitApi.Kind.ON_DEMAND, DirectDebitApi.Period.MONTHLY, "10.00", "Bus pass");
    }

    @Test
    void departmentRequestsNeedPlayerConsentAndReserveAgainstOneCap() throws Exception {
        setupKey();
        enable("business.direct_debits");
        long sub = insertSubscription(OWNER, "GOVERNMENT", 1, null, "https://example.test", "abc", true, 0);
        exec("UPDATE webhook_subscription SET api_key_id=7 WHERE subscription_id=?", ps -> ps.setLong(1, sub));
        debits.subscribe(GOV, sub, true);
        var proposal = debits.propose(GOV, request(), "pass");
        long id = ((Number) proposal.get("id")).longValue();
        assertThat(proposal.get("status")).isEqualTo("PENDING");
        assertThat(debits.propose(GOV, request(), "pass")).isEqualTo(proposal);
        assertThatThrownBy(() -> debits.propose(GOV, request(), "other")).isInstanceOf(ApiException.class);
        var charge = new DirectDebitApi.Charge("6", "ticket");
        assertThatThrownBy(() -> debits.charge(GOV, id, charge, "one")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> debits.decide(GOV, placeholderOwner(2), id, true))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> debits.decide(STAFF, OWNER, id, true)).isInstanceOf(ApiException.class);
        debits.decide(STAFF, placeholderOwner(2), id, true);
        assertThatThrownBy(() -> debits.decide(STAFF, placeholderOwner(2), id, false))
                .isInstanceOf(ApiException.class);
        var reserved = debits.charge(GOV, id, charge, "one");
        assertThat(debits.charge(GOV, id, charge, "one")).isEqualTo(reserved);
        assertThatThrownBy(() -> debits.charge(GOV, id, charge, "two"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("limit");
        assertThat(debits.detail(GOV, id, Long.MAX_VALUE).collections()).hasSize(1);
        exec("UPDATE direct_debit_collection SET status='FAILED',queued=0", ps -> {});
        debits.cancel(GOV, id);
        assertThat(deliveries.findDue(10, true))
                .extracting(d -> d.getDebitEvent())
                .containsExactly("accepted", "failed", "cancelled");
        assertThat(matBalance(1)).isEqualByComparingTo("1000");
    }

    @Test
    void scopedBusinessKeyCannotReadSiblingRequestsOrApprove() throws Exception {
        enable("business.direct_debits");
        insertAccount(1, "BUSINESS", null, "Shop");
        insertAccount(2, "PERSONAL", null, "Customer");
        insertAccount(3, "BUSINESS", null, "Sibling");
        insertFirm(4, "Store", OWNER, 1);
        linkFirmAccount(4, 1);
        linkFirmAccount(4, 3);
        var firm = new VerifiedToken(10, OWNER, "BUSINESS", null, 4L);
        var sibling = new VerifiedToken(11, OWNER, "BUSINESS", 3L, 4L);
        var id = ((Number) debits.propose(firm, request(), "shop").get("id")).longValue();
        assertThat(debits.list(sibling, Long.MAX_VALUE)).isEmpty();
        assertThatThrownBy(() -> debits.cancel(sibling, id)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> debits.decide(firm, placeholderOwner(2), id, true))
                .isInstanceOf(ApiException.class);
        debits.decide(STAFF, placeholderOwner(2), id, false);
        assertThat(debits.detail(firm, id, Long.MAX_VALUE).mandate().get("status"))
                .isEqualTo("REJECTED");
    }

    @Test
    void salaryUsesKeyLimitsAndApiFinesCollectOnceAtIssue() throws Exception {
        setupKey();
        var player = placeholderOwner(2);
        var salary = new DepartmentService.Salary("20");
        departments.salary(GOV, player, salary);
        long txn = departments.pay(GOV, player, "week1", salary);
        assertThat(departments.pay(GOV, player, "week1", salary)).isEqualTo(txn);
        assertThatThrownBy(() -> departments.pay(GOV, player, "week2", salary)).isInstanceOf(ApiException.class);
        assertThat(departments.history(GOV, Long.MAX_VALUE)).hasSize(1);
        var fine = new DepartmentService.Fine(player, "5", "Ticket");
        // Default config collects at issue time, like in-game /fine.
        long id = departments.issue(GOV, fine, "ticket");
        assertThat(matBalance(2)).isEqualByComparingTo("15");
        // A replay returns the same id and does not collect twice.
        assertThat(departments.issue(GOV, fine, "ticket")).isEqualTo(id);
        assertThat(matBalance(2)).isEqualByComparingTo("15");
        // Settled fines cannot be paid or withdrawn again.
        assertThatThrownBy(() -> departments.payFine(STAFF, player, id)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> departments.withdraw(GOV, id)).isInstanceOf(ApiException.class);
        var row = departments.fines(GOV, Long.MAX_VALUE).getFirst();
        assertThat(row.get("txnId")).isNotNull();
        assertThat((java.math.BigDecimal) row.get("outstanding")).isZero();
        assertThat(rowCount("government_fines")).isEqualTo(1);
        // A payer who cannot afford it gets an error and no notice is left behind.
        var tooBig = new DepartmentService.Fine(player, "500", "Too big");
        assertThatThrownBy(() -> departments.issue(GOV, tooBig, "big")).isInstanceOf(ApiException.class);
        assertThat(matBalance(2)).isEqualByComparingTo("15");
        assertThat(rowCount("government_fine_notice")).isEqualTo(1);
        assertThat(rowCount("government_fines")).isEqualTo(1);
        var today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        var report = departments.report(GOV, today, today.plusDays(1));
        assertThat((java.math.BigDecimal) report.get("net")).isEqualByComparingTo("-15");
        assertThat((java.math.BigDecimal) report.get("outstandingFinesNow")).isZero();
    }

    @Autowired
    OutstandingFineNoticeMigration noticeMigration;

    private void legacyNotice(UUID player, String amount, String request) throws Exception {
        exec(
                "INSERT INTO government_fine_notice (gov_account_id,player_uuid_bin,amount,reason,issued_by_uuid_bin,issued_at,api_key_id,request_id) "
                        + "VALUES (1,uuid_to_bin(?),?,'Old',uuid_to_bin(?),UTC_TIMESTAMP(),7,?)",
                ps -> {
                    ps.setString(1, player.toString());
                    ps.setString(2, amount);
                    ps.setString(3, OWNER.toString());
                    ps.setString(4, request);
                });
    }

    @Test
    void migrationDebitsOutstandingNoticesOnceAndLeavesUnaffordableOnes() throws Exception {
        setupKey();
        var player = placeholderOwner(2);
        var salary = new DepartmentService.Salary("20");
        departments.salary(GOV, player, salary);
        departments.pay(GOV, player, "week1", salary);
        legacyNotice(player, "5", "old-small");
        legacyNotice(player, "500", "old-big");
        assertThat(matBalance(2)).isEqualByComparingTo("20");
        assertThat(noticeMigration.collectAll()).isEqualTo(1);
        assertThat(matBalance(2)).isEqualByComparingTo("15");
        assertThat(rowCount("government_fines")).isEqualTo(1);
        // The unaffordable notice stays outstanding; a second pass debits nothing more.
        assertThat(departments.outstandingNoticeIds()).hasSize(1);
        assertThat(noticeMigration.collectAll()).isZero();
        assertThat(matBalance(2)).isEqualByComparingTo("15");
    }

    @Test
    void racingApiChargesCannotOverbookAMandate() throws Exception {
        setupKey();
        enable("business.direct_debits");
        long id = ((Number) debits.propose(GOV, request(), "race").get("id")).longValue();
        debits.decide(STAFF, placeholderOwner(2), id, true);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var start = new CountDownLatch(1);
            var results = IntStream.range(0, 4)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();
                        try {
                            debits.charge(GOV, id, new DirectDebitApi.Charge("4.00", null), "ride-" + i);
                            return 1;
                        } catch (ApiException e) {
                            assertThat(e.getErrorCode()).isEqualTo("CAP_EXCEEDED");
                            return 0;
                        }
                    }))
                    .toList();
            start.countDown();
            int reserved = 0;
            for (var result : results) reserved += result.get();
            assertThat(reserved).isEqualTo(2);
            assertThat(rowCount("direct_debit_collection")).isEqualTo(2);
        }
    }
}
