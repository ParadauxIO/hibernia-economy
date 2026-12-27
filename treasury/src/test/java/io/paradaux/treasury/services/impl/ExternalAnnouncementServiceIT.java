package io.paradaux.treasury.services.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.paradaux.hibernia.framework.i18n.Message;
import io.paradaux.treasury.mappers.ExternalAnnouncementMapper;
import io.paradaux.treasury.mappers.GovernmentFineMapper;
import io.paradaux.treasury.model.economy.GovernmentFine;
import io.paradaux.treasury.services.AccountService;
import io.paradaux.treasury.services.FineWebhookService;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import io.paradaux.treasury.testsupport.TestFeatureFlags;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** ADT-310: announcements for ledger transactions written outside the in-game plugins. */
class ExternalAnnouncementServiceIT extends IntegrationTestBase {

    private static final String FLAG = ExternalAnnouncementService.FLAG;
    private static final UUID ALEX = UUID.fromString("a1e00000-0000-4000-8000-000000000001");
    private static final UUID BLAKE = UUID.fromString("b1a00000-0000-4000-8000-000000000002");
    private static final UUID KEY_OWNER = UUID.fromString("0e000000-0000-4000-8000-000000000003");

    private TestFeatureFlags flags;
    private Message message;
    private FineWebhookService webhook;
    private ExternalAnnouncementMapper mapper;
    private GovernmentFineMapper fines;
    private AccountService accounts;

    @BeforeEach
    void setUp() throws Exception {
        flags = injector.getInstance(TestFeatureFlags.class);
        message = mock(Message.class);
        webhook = mock(FineWebhookService.class);
        mapper = injector.getInstance(ExternalAnnouncementMapper.class);
        fines = injector.getInstance(GovernmentFineMapper.class);
        accounts = injector.getInstance(AccountService.class);
        sql(
                "INSERT INTO accounts (account_id, account_type, owner_uuid_bin, display_name, allow_overdraft, credit_limit) VALUES "
                        + "(1, 'PERSONAL', " + bin(ALEX) + ", 'Alex', 1, 1000),"
                        + "(2, 'PERSONAL', " + bin(BLAKE) + ", 'Blake', 1, 1000),"
                        + "(3, 'GOVERNMENT', " + bin(KEY_OWNER) + ", 'Treasury Fines', 1, 1000)");
    }

    private ExternalAnnouncementService service() {
        return new ExternalAnnouncementService(mapper, fines, flags, webhook, accounts, message, 50, 3600, 0);
    }

    @Test
    void doesNothingWhileTheFlagIsOff() throws Exception {
        long txn = transfer("rest-api", 3, 1, "5.00", 0);
        fine(txn, true);

        service().runOnce();
        service().runOnce();

        assertThat(cursor()).isNull();
        verifyNoInteractions(message, webhook);
    }

    @Test
    void firstRunWithTheFlagOnStartsAtTheNewestTransactionAndAnnouncesNothing() throws Exception {
        long old = transfer("rest-api", 1, 2, "9.00", 0);
        fine(transfer("rest-api", 1, 3, "5.00", 0), true);
        flags.set(FLAG, true);

        service().runOnce();

        assertThat(cursor()).isGreaterThan(old);
        service().runOnce();
        verifyNoInteractions(message, webhook);
    }

    @Test
    void anApiFineIsPostedAndNoticedOnceAndNotAgain() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        long txn = transfer("rest-api", 1, 3, "5.00", 0);
        long fineId = fine(txn, true);

        service().runOnce();
        service().runOnce();

        ArgumentCaptor<GovernmentFine> posted = ArgumentCaptor.forClass(GovernmentFine.class);
        verify(webhook, times(1)).sendFineIssued(posted.capture());
        assertThat(posted.getValue().getFineId()).isEqualTo(fineId);
        verify(message, times(1)).send(ALEX, "treasury.fine.issued.notify", "amount", "$5.00", "reason", "speeding");
        verify(webhook, never()).sendFineRevoked(any());
    }

    @Test
    void anApiTransferToAPersonalAccountIsNoticedWithItsSource() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        transfer("rest-api", 1, 2, "12.50", 0);

        service().runOnce();
        service().runOnce();

        verify(message, times(1)).send(BLAKE, "treasury.pay.received.api", "amount", "$12.50", "sender", "Alex");
        verify(message, never()).send(eq(ALEX), any(String.class), any(Object[].class));
        verifyNoInteractions(webhook);
    }

    @Test
    void transfersWrittenByInGamePluginsAreNeverAnnounced() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        transfer("Treasury-Pay", 1, 2, "1.00", 0);
        fine(transfer("Treasury-Core", 1, 3, "2.00", 0), false);
        transfer("business-direct-debit", 1, 2, "3.00", 0);
        transfer(null, 1, 2, "4.00", 0);

        service().runOnce();

        verifyNoInteractions(message, webhook);
        assertThat(cursor()).isNotNull();
    }

    @Test
    void transactionsOlderThanTheAgeLimitAreSkippedButPassed() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        long stale = transfer("rest-api", 1, 2, "7.00", 2 * 3600);

        service().runOnce();

        verifyNoInteractions(message, webhook);
        assertThat(cursor()).isEqualTo(stale);
    }

    @Test
    void aFullBatchAdvancesOnlyToItsLastTransactionAndTheRestFollowsNextRun() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        transfer("rest-api", 1, 2, "1.00", 0);
        transfer("rest-api", 1, 2, "2.00", 0);
        transfer("rest-api", 1, 2, "3.00", 0);
        var small = new ExternalAnnouncementService(mapper, fines, flags, webhook, accounts, message, 2, 3600, 0);

        small.runOnce();
        verify(message, times(2)).send(eq(BLAKE), eq("treasury.pay.received.api"), any(Object[].class));
        small.runOnce();
        verify(message, times(3)).send(eq(BLAKE), eq("treasury.pay.received.api"), any(Object[].class));
        small.runOnce();
        verify(message, times(3)).send(eq(BLAKE), eq("treasury.pay.received.api"), any(Object[].class));
    }

    @Test
    void aTransactionStillWithinTheSettleWindowIsLeftForALaterRun() throws Exception {
        flags.set(FLAG, true);
        var settling =
                new ExternalAnnouncementService(mapper, fines, flags, webhook, accounts, message, 50, 3600, 3600);
        settling.runOnce();
        transfer("rest-api", 1, 2, "1.00", 0);

        settling.runOnce();

        verifyNoInteractions(message);
        service().runOnce();
        verify(message, times(1)).send(eq(BLAKE), eq("treasury.pay.received.api"), any(Object[].class));
    }

    @Test
    void aTransactionIsAnnouncedOnlyOnceOlderThanTheSettleWindow() throws Exception {
        flags.set(FLAG, true);
        var production = new ExternalAnnouncementService(
                mapper,
                fines,
                flags,
                webhook,
                accounts,
                message,
                50,
                ExternalAnnouncementService.DEFAULT_MAX_AGE_SECONDS,
                ExternalAnnouncementService.DEFAULT_SETTLE_SECONDS);
        production.runOnce();
        transfer("rest-api", 1, 2, "1.00", 30);
        production.runOnce();
        verifyNoInteractions(message);

        sql("UPDATE ledger_txns SET trade_time = NOW() - INTERVAL 90 SECOND WHERE plugin_system = 'rest-api'");
        production.runOnce();
        verify(message, times(1)).send(eq(BLAKE), eq("treasury.pay.received.api"), any(Object[].class));
    }

    @Test
    void theSettleWindowDefaultExceedsTheLockWaitTimeoutAndTheAgeLimitExceedsTheWindow() {
        assertThat(ExternalAnnouncementService.DEFAULT_SETTLE_SECONDS).isGreaterThanOrEqualTo(60);
        assertThat(ExternalAnnouncementService.DEFAULT_MAX_AGE_SECONDS)
                .isGreaterThanOrEqualTo(10 * ExternalAnnouncementService.DEFAULT_SETTLE_SECONDS);
    }

    @Test
    void onlyOneOfTwoConcurrentClaimsOfTheSameRangeWins() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        long from = cursor();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<java.util.concurrent.Future<Integer>> claims = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                claims.add(pool.submit(() -> {
                    go.await();
                    return mapper.claim(from, from + 5);
                }));
            }
            go.countDown();
            int won = 0;
            for (var claim : claims) {
                won += claim.get(10, TimeUnit.SECONDS);
            }
            assertThat(won).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void twoServersRunningTogetherAnnounceAFineOnce() throws Exception {
        flags.set(FLAG, true);
        service().runOnce();
        fine(transfer("rest-api", 1, 3, "5.00", 0), true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<java.util.concurrent.Future<?>> runs = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                var server = service();
                runs.add(pool.submit(() -> {
                    go.await();
                    server.runOnce();
                    return null;
                }));
            }
            go.countDown();
            for (var run : runs) {
                run.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        verify(webhook, times(1)).sendFineIssued(any());
        verify(message, times(1)).send(eq(ALEX), eq("treasury.fine.issued.notify"), any(Object[].class));
    }

    /** Inserts a two-posting transfer {@code from -> to} and returns its txn id. */
    private long transfer(String system, int from, int to, String amount, int ageSeconds) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO ledger_txns (message, initiator_uuid_bin, plugin_system, trade_time, "
                    + "settlement_time) VALUES ('Fine: speeding', " + bin(KEY_OWNER) + ", "
                    + (system == null ? "NULL" : "'" + system + "'")
                    + ", NOW() - INTERVAL " + ageSeconds + " SECOND, NOW() - INTERVAL " + ageSeconds + " SECOND)");
            long txn;
            try (ResultSet rs = st.executeQuery("SELECT LAST_INSERT_ID()")) {
                rs.next();
                txn = rs.getLong(1);
            }
            st.executeUpdate("INSERT INTO ledger_postings (txn_id, account_id, amount) VALUES (" + txn + ", " + from
                    + ", -" + amount + "), (" + txn + ", " + to + ", " + amount + ")");
            return txn;
        }
    }

    private long fine(long txn, boolean viaApi) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO government_fines (player_uuid_bin, debtor_account_id, gov_account_id, "
                    + "amount, reason, txn_id, issued_by_uuid_bin, api_key_id, request_id) SELECT " + bin(ALEX)
                    + ", 1, 3, -MIN(p.amount), 'speeding', " + txn + ", " + bin(KEY_OWNER) + ", "
                    + (viaApi ? "7, 'req-" + txn + "'" : "NULL, NULL")
                    + " FROM ledger_postings p WHERE p.txn_id = " + txn);
            try (ResultSet rs = st.executeQuery("SELECT LAST_INSERT_ID()")) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private Long cursor() throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT last_txn_id FROM external_announcement_cursor WHERE id = 1")) {
            return rs.next() ? rs.getLong(1) : null;
        }
    }

    private void sql(String statement) throws SQLException {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            st.executeUpdate(statement);
        }
    }

    private static String bin(UUID uuid) {
        return "UNHEX('" + uuid.toString().replace("-", "") + "')";
    }
}
