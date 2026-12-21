package io.paradaux.treasuryrestapi.service;

import static io.paradaux.treasuryrestapi.service.DirectDebitApi.*;

import io.paradaux.treasuryrestapi.dto.TransferRequest;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.security.AdminScope;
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

    public DepartmentService(
            DataSource source, FeatureFlagService flags, AccountMapper accounts, TransferService transfers) {
        this.db = new JdbcTemplate(source);
        this.flags = flags;
        this.accounts = accounts;
        this.transfers = transfers;
    }

    private long department(VerifiedToken token) {
        flags.requireEnabled("treasury.government_api_keys");
        if (!"GOVERNMENT".equals(token.keyType()) || token.accountId() == null) throw forbidden();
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

    @Transactional
    public long issue(VerifiedToken token, Fine fine, String key) {
        long account = department(token);
        requestId(key);
        personal(fine.playerUuid());
        String reason = text(fine.reason(), 200);
        BigDecimal amount = TransferService.validatedAmount(fine.amount());
        db.update(
                """
                INSERT INTO government_fine_notice
                  (gov_account_id,player_uuid_bin,amount,reason,issued_by_uuid_bin,issued_at,api_key_id,request_id)
                VALUES (?,uuid_to_bin(?),?,?,uuid_to_bin(?),UTC_TIMESTAMP(),?,?)
                ON DUPLICATE KEY UPDATE notice_id=notice_id
                """,
                account,
                fine.playerUuid().toString(),
                amount,
                reason,
                token.ownerUuid().toString(),
                token.keyId(),
                key);
        var ids = db.queryForList(
                """
                SELECT notice_id FROM government_fine_notice WHERE api_key_id=? AND request_id=? AND gov_account_id=?
                AND player_uuid_bin=uuid_to_bin(?) AND amount=? AND BINARY reason=? FOR UPDATE
                """, Long.class, token.keyId(), key, account, fine.playerUuid().toString(), amount, reason);
        if (ids.isEmpty()) throw conflict();
        long id = ids.getFirst();
        // Collected at issue time like in-game /fine. A replay of a settled or withdrawn notice matches no row here,
        // so one key never collects twice. A failed collection (insufficient funds) rolls the notice back with it.
        if (!db.queryForList(
                        "SELECT 1 FROM government_fine_notice WHERE notice_id=? AND fine_id IS NULL AND cancelled_at IS NULL",
                        Integer.class,
                        id)
                .isEmpty()) {
            settle(id, fine.playerUuid(), token.ownerUuid(), true);
        }
        return id;
    }

    public List<Map<String, Object>> fines(VerifiedToken token, long before) {
        return db.queryForList("""
                SELECT n.notice_id AS id,bin_to_uuid(n.player_uuid_bin) AS playerUuid,n.reason,n.amount,n.issued_at AS issuedAt,
                  IF(n.fine_id IS NULL AND n.cancelled_at IS NULL,n.amount,0) AS outstanding,
                  n.cancelled_at AS cancelledAt,n.fine_id AS fineId,f.txn_id AS txnId,f.issued_at AS paidAt,f.revoked_at AS revokedAt
                FROM government_fine_notice n LEFT JOIN government_fines f ON f.fine_id=n.fine_id
                WHERE n.gov_account_id=? AND n.notice_id<? ORDER BY n.notice_id DESC LIMIT 50
                """, department(token), before);
    }

    public void withdraw(VerifiedToken token, long id) {
        if (db.update("""
                UPDATE government_fine_notice SET cancelled_at=UTC_TIMESTAMP()
                WHERE gov_account_id=? AND notice_id=? AND fine_id IS NULL AND cancelled_at IS NULL
                """, department(token), id) != 1) throw conflict();
    }

    /** Ids of notices issued before API fines collected at issue time (PAR-612) that are still unpaid. */
    public List<Long> outstandingNoticeIds() {
        return db.queryForList(
                "SELECT notice_id FROM government_fine_notice WHERE fine_id IS NULL AND cancelled_at IS NULL ORDER BY notice_id",
                Long.class);
    }

    /** Debits one pre-existing notice now, as the issuing key owner, exactly like a fine issued today. */
    @Transactional
    public void collectOutstandingNotice(long id) {
        var rows = db.queryForList(
                "SELECT bin_to_uuid(player_uuid_bin) AS player, bin_to_uuid(issued_by_uuid_bin) AS issuer FROM government_fine_notice WHERE notice_id=?",
                id);
        if (rows.isEmpty()) throw conflict();
        settle(
                id,
                UUID.fromString((String) rows.getFirst().get("player")),
                UUID.fromString((String) rows.getFirst().get("issuer")),
                true);
    }

    // Only the linked player can settle. The row lock serializes payment with withdrawal
    // and the postings, fine history and notice update share one transaction.
    @Transactional
    public void payFine(VerifiedToken token, UUID player, long id) {
        AdminScope.require(token);
        flags.requireEnabled("treasury.government_api_keys");
        settle(id, player, player, false);
    }

    // Immediate collection mirrors in-game /fine: the issuer is the ledger initiator and the debit skips only
    // the requires-authorization gate, still failing on insufficient funds.
    private void settle(long id, UUID player, UUID initiator, boolean bypassAuthRequired) {
        var rows = db.queryForList("""
                SELECT gov_account_id,amount,reason FROM government_fine_notice WHERE notice_id=?
                AND player_uuid_bin=uuid_to_bin(?) AND cancelled_at IS NULL AND fine_id IS NULL FOR UPDATE
                """, id, player.toString());
        if (rows.isEmpty()) throw conflict();
        var notice = rows.getFirst();
        long destination = ((Number) notice.get("gov_account_id")).longValue();
        validateAccount(destination);
        long source = personal(player);
        var payment = transfers.executeTransfer(
                source,
                destination,
                (BigDecimal) notice.get("amount"),
                "Fine #" + id + ": " + notice.get("reason"),
                initiator,
                null,
                bypassAuthRequired);
        db.update("""
                INSERT INTO government_fines (player_uuid_bin,debtor_account_id,gov_account_id,amount,reason,txn_id,issued_by_uuid_bin)
                SELECT player_uuid_bin,?,gov_account_id,amount,reason,?,issued_by_uuid_bin FROM government_fine_notice WHERE notice_id=?
                """, source, payment.txnId(), id);
        db.update("UPDATE government_fine_notice SET fine_id=LAST_INSERT_ID() WHERE notice_id=?", id);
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
        return db.queryForMap("""
                SELECT COALESCE(SUM(GREATEST(p.amount,0)),0) AS revenue,
                    COALESCE(SUM(GREATEST(-p.amount,0)),0) AS expenditure,COALESCE(SUM(p.amount),0) AS net,
                    (SELECT COALESCE(SUM(amount),0) FROM government_fine_notice WHERE gov_account_id=?
                       AND fine_id IS NULL AND cancelled_at IS NULL) AS outstandingFinesNow
                FROM ledger_postings p JOIN ledger_txns t ON t.txn_id=p.txn_id
                WHERE p.account_id=? AND t.settlement_time>=? AND t.settlement_time<?
                """, account, account, from, until);
    }
}
