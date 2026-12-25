package io.paradaux.treasuryrestapi.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.treasuryrestapi.security.VerifiedToken;
import io.paradaux.treasuryrestapi.testsupport.EmbeddedDbIT;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * {@code GET /government/report} reads a txn-id range derived from the date window
 * (ADT-271). The totals must equal those of the straightforward join over the whole
 * account history, including postings on the window's edges, ties on the settlement
 * time and a transaction that settled out of id order.
 */
class DepartmentReportIT extends EmbeddedDbIT {

    @Autowired
    private DepartmentService departments;

    @Autowired
    private FeatureFlagService flags;

    private static final UUID OWNER = UUID.randomUUID();
    private static final VerifiedToken GOV = new VerifiedToken(7, OWNER, "GOVERNMENT", 1L, null);

    private void txn(LocalDateTime settled, int account, String amount) {
        long id = execReturningKey(
                "INSERT INTO ledger_txns (message, settlement_time, initiator_uuid_bin, plugin_system) "
                        + "VALUES ('t', ?, ?, 'test')",
                ps -> {
                    ps.setObject(1, settled);
                    ps.setBytes(2, io.paradaux.treasuryrestapi.testsupport.EmbeddedMariaDb.uuidBytes(OWNER));
                });
        exec("INSERT INTO ledger_postings (txn_id, account_id, amount, memo) VALUES (?,?,?, 'm')", ps -> {
            ps.setLong(1, id);
            ps.setInt(2, account);
            ps.setBigDecimal(3, new BigDecimal(amount));
        });
    }

    /** The reference query: every posting of the account joined to its transaction. */
    private Map<String, Object> reference(LocalDate from, LocalDate until) {
        return new org.springframework.jdbc.core.JdbcTemplate(dataSource).queryForMap("""
                SELECT COALESCE(SUM(GREATEST(p.amount,0)),0) AS revenue,
                    COALESCE(SUM(GREATEST(-p.amount,0)),0) AS expenditure,COALESCE(SUM(p.amount),0) AS net
                FROM ledger_postings p JOIN ledger_txns t ON t.txn_id=p.txn_id
                WHERE p.account_id=? AND t.settlement_time>=? AND t.settlement_time<?
                """, 1L, from, until);
    }

    @Test
    void reportMatchesTheFullJoinForEveryWindow() throws Exception {
        exec(
                "INSERT INTO feature_flags(name,description,enabled) VALUES ('treasury.government_api_keys','t',1)",
                ps -> {});
        long until = System.nanoTime() + 10_000_000_000L;
        while (!flags.isEnabled("treasury.government_api_keys") && System.nanoTime() < until) Thread.sleep(25);
        insertAccount(1, "GOVERNMENT", OWNER, "Transport");
        insertAccount(2, "PERSONAL", null, "Other");
        LocalDate base = LocalDate.of(2026, 3, 10);
        // Older history, edge postings (midnight exactly, one second either side) and a tie.
        txn(base.minusDays(40).atTime(12, 0), 1, "5.00");
        txn(base.minusDays(1).atTime(23, 59, 59), 1, "7.00");
        txn(base.atStartOfDay(), 1, "11.00");
        txn(base.atStartOfDay(), 1, "-3.00");
        // Settled out of id order by an hour: a later id with an earlier settlement time.
        txn(base.plusDays(1).atTime(9, 0), 1, "17.00");
        txn(base.plusDays(1).atTime(8, 0), 1, "-2.00");
        txn(base.plusDays(2).atTime(8, 0), 1, "13.00");
        txn(base.plusDays(2).atTime(8, 0), 2, "99.00");
        txn(base.plusDays(5).atStartOfDay(), 1, "19.00");
        txn(base.plusDays(30).atTime(1, 0), 1, "23.00");

        List<LocalDate[]> windows = List.of(
                new LocalDate[] {base, base.plusDays(5)},
                new LocalDate[] {base, base.plusDays(1)},
                new LocalDate[] {base.minusDays(1), base},
                new LocalDate[] {base.plusDays(2), base.plusDays(3)},
                new LocalDate[] {base.plusDays(1), base.plusDays(6)},
                new LocalDate[] {base.minusDays(60), base.plusDays(60)},
                new LocalDate[] {base.plusDays(100), base.plusDays(101)},
                new LocalDate[] {base.minusDays(100), base.minusDays(99)});
        for (LocalDate[] w : windows) {
            Map<String, Object> expected = reference(w[0], w[1]);
            Map<String, Object> actual = departments.report(GOV, w[0], w[1]);
            for (String key : List.of("revenue", "expenditure", "net")) {
                assertThat((BigDecimal) actual.get(key))
                        .as("%s for %s..%s", key, w[0], w[1])
                        .isEqualByComparingTo((BigDecimal) expected.get(key));
            }
        }
        assertThat((BigDecimal) departments.report(GOV, base, base.plusDays(5)).get("net"))
                .isEqualByComparingTo("36.00");
    }
}
