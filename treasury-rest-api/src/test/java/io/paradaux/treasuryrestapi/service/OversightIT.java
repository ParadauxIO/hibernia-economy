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
}
