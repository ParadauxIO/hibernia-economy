package io.paradaux.treasuryrestapi.service;

import static io.paradaux.treasuryrestapi.service.DirectDebitApi.*;

import io.paradaux.treasuryrestapi.dto.TransferRequest;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.security.KeyType;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DepartmentService {
    public record Fine(UUID playerUuid, String amount, String reason) {}

    public record Salary(String amount) {}

    private final JdbcTemplate db;
    private final FeatureFlagService flags;
    private final AccountMapper accounts;
    private final TransferService transfers;
    private final ApiActivityRecorder activity;

    public DepartmentService(
            DataSource source,
            FeatureFlagService flags,
            AccountMapper accounts,
            TransferService transfers,
            ApiActivityRecorder activity) {
        this.db = new JdbcTemplate(source);
        this.flags = flags;
        this.accounts = accounts;
        this.transfers = transfers;
        this.activity = activity;
    }

    private long department(VerifiedToken token) {
        flags.requireEnabled("treasury.government_api_keys");
        if (token.keyType() != KeyType.GOVERNMENT || token.accountId() == null) throw forbidden();
        validateAccount(token.accountId());
        return token.accountId();
    }

    private void validateAccount(long id) {
        var account = accounts.findById(id);
        if (account == null || account.isArchived() || !"GOVERNMENT".equals(account.getAccountType()))
            throw forbidden();
    }

    private long personal(UUID player) {
        if (player == null) throw invalid();
        Long account = accounts.findPersonalAccountIdByOwner(player);
        if (account == null) throw missing();
        return account;
    }

    /**
     * Debits the player now, like in-game {@code /fine}: one transfer to the key's government account that skips only
     * the requires-authorization gate and still fails on insufficient funds, plus one {@code government_fines} row.
     * A failed debit throws, so nothing is recorded. The (key, Idempotency-Key) pair is unique on the fine row, so a
     * replay returns the original fine and never collects twice (PAR-612).
     */
    @Transactional
    public long issue(VerifiedToken token, Fine fine, String key) {
        long account = department(token);
        requestId(key);
        long source = personal(fine.playerUuid());
        String reason = text(fine.reason(), 200);
        BigDecimal amount = TransferService.validatedAmount(fine.amount());
        var existing = db.queryForList("""
                SELECT fine_id,(gov_account_id=? AND player_uuid_bin=uuid_to_bin(?) AND amount=? AND BINARY reason=?) AS same
                FROM government_fines WHERE api_key_id=? AND request_id=? FOR UPDATE
                """, account, fine.playerUuid().toString(), amount, reason, token.keyId(), key);
        if (!existing.isEmpty()) {
            var row = existing.getFirst();
            if (((Number) row.get("same")).intValue() != 1) throw conflict();
            activity.recordReplay();
            return ((Number) row.get("fine_id")).longValue();
        }
        var payment =
                transfers.executeTransfer(source, account, amount, "Fine: " + reason, token.ownerUuid(), null, true);
        try {
            db.update(
                    """
                    INSERT INTO government_fines
                      (player_uuid_bin,debtor_account_id,gov_account_id,amount,reason,txn_id,issued_by_uuid_bin,api_key_id,request_id)
                    VALUES (uuid_to_bin(?),?,?,?,?,?,uuid_to_bin(?),?,?)
                    """,
                    fine.playerUuid().toString(),
                    source,
                    account,
                    amount,
                    reason,
                    payment.txnId(),
                    token.ownerUuid().toString(),
                    token.keyId(),
                    key);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // A concurrent request with the same key won; this one rolls back its debit and the retry replays.
            throw conflict();
        }
        return db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    public List<Map<String, Object>> fines(VerifiedToken token, long before) {
        return db.queryForList("""
                SELECT fine_id AS id,bin_to_uuid(player_uuid_bin) AS playerUuid,reason,amount,issued_at AS issuedAt,
                  txn_id AS txnId,revoked_at AS revokedAt
                FROM government_fines WHERE gov_account_id=? AND api_key_id IS NOT NULL AND fine_id<?
                ORDER BY fine_id DESC LIMIT 50
                """, department(token), before);
    }

    public void salary(VerifiedToken token, UUID player, Salary salary) {
        long account = department(token);
        personal(player);
        db.update("""
                INSERT INTO government_payroll (gov_account_id,player_uuid_bin,amount,updated_at,api_key_id)
                VALUES (?,uuid_to_bin(?),?,UTC_TIMESTAMP(),?)
                ON DUPLICATE KEY UPDATE amount=VALUES(amount),updated_at=VALUES(updated_at),api_key_id=VALUES(api_key_id)
                """, account, player.toString(), TransferService.validatedAmount(salary.amount()), token.keyId());
    }

    public void remove(VerifiedToken token, UUID player) {
        db.update(
                "DELETE FROM government_payroll WHERE gov_account_id=? AND player_uuid_bin=uuid_to_bin(?)",
                department(token),
                player.toString());
    }

    public List<Map<String, Object>> roster(VerifiedToken token, int offset) {
        if (offset < 0) throw invalid();
        return db.queryForList("""
                SELECT bin_to_uuid(player_uuid_bin) AS playerUuid,amount,updated_at AS updatedAt
                FROM government_payroll WHERE gov_account_id=? ORDER BY player_uuid_bin LIMIT 50 OFFSET ?
                """, department(token), offset);
    }

    @Transactional
    public long pay(VerifiedToken token, UUID player, String key, Salary expected) {
        long account = department(token);
        requestId(key);
        BigDecimal amount = TransferService.validatedAmount(expected.amount());
        var salaries = db.queryForList("""
                SELECT amount FROM government_payroll WHERE gov_account_id=? AND player_uuid_bin=uuid_to_bin(?) FOR UPDATE
                """, BigDecimal.class, account, player.toString());
        var prior = db.queryForList("""
                SELECT txn_id,amount,bin_to_uuid(player_uuid_bin) AS player FROM government_payroll_payment
                WHERE gov_account_id=? AND request_id=? FOR UPDATE
                """, account, key);
        if (!prior.isEmpty()) {
            var row = prior.getFirst();
            if (!player.toString().equalsIgnoreCase(row.get("player").toString())
                    || amount.compareTo((BigDecimal) row.get("amount")) != 0) throw conflict();
            activity.recordReplay();
            return ((Number) row.get("txn_id")).longValue();
        }
        if (salaries.isEmpty() || salaries.getFirst().compareTo(amount) != 0) throw conflict();
        var payment = transfers.transfer(
                token, new TransferRequest(null, personal(player), amount.toPlainString(), "Department payroll"), null);
        db.update("""
                INSERT INTO government_payroll_payment(gov_account_id,request_id,player_uuid_bin,amount,txn_id,paid_at,api_key_id)
                VALUES (?,?,uuid_to_bin(?),?,?,UTC_TIMESTAMP(),?)
                """, account, key, player.toString(), amount, payment.txnId(), token.keyId());
        return payment.txnId();
    }

    public List<Map<String, Object>> history(VerifiedToken token, long before) {
        return db.queryForList("""
                SELECT txn_id AS txnId,bin_to_uuid(player_uuid_bin) AS playerUuid,amount,paid_at AS paidAt
                FROM government_payroll_payment WHERE gov_account_id=? AND txn_id<? ORDER BY txn_id DESC LIMIT 50
                """, department(token), before);
    }

    public Map<String, Object> report(VerifiedToken token, LocalDate from, LocalDate until) {
        if (!until.isAfter(from) || until.isAfter(from.plusDays(366))) throw invalid();
        long account = department(token);
        // ledger_postings has no time column, so the settlement window is first turned into
        // a txn_id range with two index-only probes of idx_ledger_settle_time. The range is
        // widened by a day each side: settlement_time is written at insert time, so txn ids
        // settle out of order only by seconds. The settlement_time predicate below keeps the
        // result exact for everything inside the range.
        Long first = firstTxnAtOrAfter(from.minusDays(1));
        Long after = first == null ? Long.valueOf(0) : firstTxnAtOrAfter(until.plusDays(1)); // no txns: empty range
        return db.queryForMap(
                """
                SELECT COALESCE(SUM(GREATEST(p.amount,0)),0) AS revenue,
                    COALESCE(SUM(GREATEST(-p.amount,0)),0) AS expenditure,COALESCE(SUM(p.amount),0) AS net
                FROM ledger_postings p JOIN ledger_txns t ON t.txn_id=p.txn_id
                WHERE p.account_id=? AND p.txn_id>=? AND p.txn_id<? AND t.settlement_time>=? AND t.settlement_time<?
                """, account, first == null ? 0L : first, after == null ? Long.MAX_VALUE : after, from, until);
    }

    private Long firstTxnAtOrAfter(LocalDate day) {
        var ids = db.queryForList(
                "SELECT txn_id FROM ledger_txns WHERE settlement_time>=? ORDER BY settlement_time,txn_id LIMIT 1",
                Long.class,
                day);
        return ids.isEmpty() ? null : ids.getFirst();
    }
}
