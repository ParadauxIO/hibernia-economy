package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.mapper.FirmMapper;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.KeyType;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DirectDebitApi {
    public enum Kind {
        RECURRING,
        ON_DEMAND
    }

    public enum Period {
        DAILY,
        WEEKLY,
        MONTHLY
    }

    public record Proposal(UUID payerUuid, Kind kind, Period period, String limit, String reference) {}

    public record Charge(String amount, String memo) {}

    public record Detail(Map<String, Object> mandate, List<Map<String, Object>> collections) {}

    private final JdbcTemplate db;
    private final FeatureFlagService flags;
    private final AccountMapper accounts;
    private final FirmMapper firms;

    public DirectDebitApi(DataSource source, FeatureFlagService flags, AccountMapper accounts, FirmMapper firms) {
        this.db = new JdbcTemplate(source);
        this.flags = flags;
        this.accounts = accounts;
        this.firms = firms;
    }

    private static final String COLUMNS = """
            SELECT m.mandate_id AS id, m.payee_account_id AS accountId, bin_to_uuid(m.payer_uuid_bin) AS payerUuid,
                   m.kind,m.period,m.cap,m.reference,m.status,m.expires_at AS expiresAt,m.next_due_at AS nextDueAt
            FROM direct_debit_mandate m
            """;

    // Match the original payee AND current account authority, including after a firm changes defaults.
    private static final String SCOPE = """
            WHERE m.firm_id <=> ? AND (? IS NULL OR m.payee_account_id=?)
              AND EXISTS (SELECT 1 FROM accounts a WHERE a.account_id=m.payee_account_id AND a.is_archived=0
                AND ((m.firm_id IS NULL AND a.account_type='GOVERNMENT') OR
                 (a.account_type='BUSINESS' AND EXISTS (SELECT 1 FROM firm_accounts fa
                  WHERE fa.account_id=a.account_id AND fa.firm_id=m.firm_id AND fa.removed_at IS NULL))))
            """;

    private void check(VerifiedToken token) {
        flags.requireEnabled("business.direct_debits");
        if (token.keyType() == KeyType.GOVERNMENT && token.accountId() != null && token.firmId() == null) {
            flags.requireEnabled("treasury.government_api_keys");
        } else if (token.keyType() == KeyType.BUSINESS && token.firmId() != null) {
            var firm = firms.findFirmById(token.firmId());
            if (firm == null || firm.isArchived()) throw forbidden();
        } else throw forbidden();
    }

    private long destination(VerifiedToken token) {
        Long id = token.accountId();
        if (id == null) id = firms.findFirmById(token.firmId()).getDefaultAccountId();
        if (id == null || (token.firmId() != null && firms.isFirmAccount(token.firmId(), id) == 0)) throw forbidden();
        var account = accounts.findById(id);
        if (account == null
                || account.isArchived()
                || account.isRequiresAuthorization()
                || !token.keyType().matches(account.getAccountType())) throw forbidden();
        return id;
    }

    public List<Map<String, Object>> list(VerifiedToken t, long before) {
        check(t);
        return db.queryForList(
                COLUMNS + SCOPE + " AND m.mandate_id<? ORDER BY m.mandate_id DESC LIMIT 50",
                t.firmId(),
                t.accountId(),
                t.accountId(),
                before);
    }

    private Map<String, Object> find(VerifiedToken t, long id, boolean lock) {
        check(t);
        var rows = db.queryForList(
                COLUMNS + SCOPE + " AND m.mandate_id=?" + (lock ? " FOR UPDATE" : ""),
                t.firmId(),
                t.accountId(),
                t.accountId(),
                id);
        if (rows.isEmpty()) throw missing();
        return rows.getFirst();
    }

    public Detail detail(VerifiedToken t, long id, long before) {
        return new Detail(find(t, id, false), db.queryForList("""
                SELECT collection_id AS id,amount,status,memo,attempts,txn_id AS txnId,updated_at AS updatedAt
                FROM direct_debit_collection WHERE mandate_id=? AND collection_id<? ORDER BY collection_id DESC LIMIT 50
                """, id, before));
    }

    @Transactional
    public Map<String, Object> propose(VerifiedToken t, Proposal p, String key) {
        check(t);
        requestId(key);
        if (p.payerUuid() == null || p.kind() == null || p.period() == null) throw invalid();
        String reference = text(p.reference(), 100);
        BigDecimal cap = TransferService.validatedAmount(p.limit());
        long account = destination(t);
        Long payer = accounts.findPersonalAccountIdByOwner(p.payerUuid());
        if (payer == null || payer == account) throw invalid();
        db.update("""
                UPDATE direct_debit_mandate SET status='EXPIRED',ended_at=UTC_TIMESTAMP()
                WHERE firm_id <=> ? AND (? IS NOT NULL OR payee_account_id=?) AND payer_uuid_bin=uuid_to_bin(?)
                  AND status='PENDING' AND expires_at<=UTC_TIMESTAMP()
                """, t.firmId(), t.firmId(), account, p.payerUuid().toString());
        try {
            db.update(
                    """
                    INSERT INTO direct_debit_mandate (firm_id,payee_account_id,payer_account_id,payer_uuid_bin,
                    kind,period,cap,amount,reference,proposed_by_uuid_bin,proposed_at,expires_at,api_key_id,request_id)
                    VALUES (?,?,?,uuid_to_bin(?),?,?,?,?,?,uuid_to_bin(?),UTC_TIMESTAMP(),UTC_TIMESTAMP()+INTERVAL 7 DAY,?,?)
                    """,
                    t.firmId(),
                    account,
                    payer,
                    p.payerUuid().toString(),
                    p.kind().name(),
                    p.period().name(),
                    cap,
                    p.kind() == Kind.RECURRING ? cap : null,
                    reference,
                    t.ownerUuid().toString(),
                    t.keyId(),
                    key);
        } catch (DuplicateKeyException duplicate) {
            // Either a replay or another open request. Only replay identical terms.
        }
        var ids = db.queryForList(
                """
                SELECT mandate_id FROM direct_debit_mandate WHERE api_key_id=? AND request_id=? AND
                payer_uuid_bin=uuid_to_bin(?) AND kind=? AND period=? AND cap=? AND BINARY reference=? FOR UPDATE
                """,
                Long.class,
                t.keyId(),
                key,
                p.payerUuid().toString(),
                p.kind().name(),
                p.period().name(),
                cap,
                reference);
        if (ids.isEmpty()) throw conflict();
        return find(t, ids.getFirst(), true);
    }

    @Transactional
    public Map<String, Object> charge(VerifiedToken t, long id, Charge charge, String key) {
        var m = find(t, id, true);
        requestId(key);
        var amount = TransferService.validatedAmount(charge.amount());
        String memo = charge.memo() == null ? null : text(charge.memo(), 100);
        var prior = db.queryForList(
                "SELECT collection_id AS id,status,amount,memo FROM direct_debit_collection WHERE mandate_id=? AND request_id=? FOR UPDATE",
                id,
                key);
        if (!prior.isEmpty()) {
            var row = prior.getFirst();
            if (amount.compareTo((BigDecimal) row.get("amount")) != 0 || !Objects.equals(memo, row.get("memo")))
                throw conflict();
            return row;
        }
        if (!"ACTIVE".equals(m.get("status")) || !"ON_DEMAND".equals(m.get("kind"))) throw conflict();
        // One clock sample for the cap and reservation, even across a UTC period boundary.
        var start = db.queryForObject("""
                SELECT CASE ? WHEN 'DAILY' THEN UTC_DATE()
                   WHEN 'WEEKLY' THEN DATE_SUB(UTC_DATE(),INTERVAL WEEKDAY(UTC_DATE()) DAY)
                   ELSE DATE_SUB(UTC_DATE(),INTERVAL (DAYOFMONTH(UTC_DATE())-1) DAY) END
                """, java.sql.Date.class, m.get("period"));
        var used = db.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM direct_debit_collection
                WHERE mandate_id=? AND period_start=? AND status IN ('RESERVED','COLLECTED') FOR UPDATE
                """, BigDecimal.class, id, start);
        if (used.add(amount).compareTo((BigDecimal) m.get("cap")) > 0)
            throw new ApiException(HttpStatus.CONFLICT, "CAP_EXCEEDED", "Charge exceeds the remaining period limit.");
        db.update("""
                INSERT INTO direct_debit_collection(mandate_id,period_start,amount,initiator_uuid_bin,memo,
                    created_at,updated_at,request_id,queued)
                VALUES (?,?,?,uuid_to_bin(?),?,UTC_TIMESTAMP(),UTC_TIMESTAMP(),?,1)
                """, id, start, amount, t.ownerUuid().toString(), memo, key);
        return db.queryForMap(
                "SELECT collection_id AS id,status,amount,memo FROM direct_debit_collection WHERE collection_id=LAST_INSERT_ID()");
    }

    @Transactional
    public void cancel(VerifiedToken t, long id) {
        find(t, id, true);
        if (db.update("""
                UPDATE direct_debit_mandate SET status='CANCELLED',ended_at=UTC_TIMESTAMP(),next_due_at=NULL,
                  ended_by_uuid_bin=uuid_to_bin(?),end_reason='Cancelled by payee'
                WHERE mandate_id=? AND status IN ('PENDING','ACTIVE','SUSPENDED','HELD')
                """, t.ownerUuid().toString(), id) != 1) throw conflict();
    }

    public void subscribe(VerifiedToken t, long subscription, boolean enabled) {
        check(t);
        if (db.update(
                        "UPDATE webhook_subscription SET debit_events=? WHERE subscription_id=? AND api_key_id=?",
                        enabled,
                        subscription,
                        t.keyId())
                != 1) throw missing();
    }

    public void decide(VerifiedToken t, UUID player, long id, boolean approve) {
        AdminScope.require(t);
        flags.requireEnabled("business.direct_debits");
        if (db.update("""
                UPDATE direct_debit_mandate m SET status=IF(?,'ACTIVE','REJECTED'),
                accepted_at=IF(?,UTC_TIMESTAMP(),NULL),next_due_at=IF(? AND kind='RECURRING',UTC_TIMESTAMP(),NULL),
                ended_at=IF(?,NULL,UTC_TIMESTAMP()),ended_by_uuid_bin=IF(?,NULL,payer_uuid_bin),
                end_reason=IF(?,NULL,'Rejected by customer')
                WHERE mandate_id=? AND payer_uuid_bin=uuid_to_bin(?) AND status='PENDING' AND expires_at>UTC_TIMESTAMP()
                AND EXISTS (SELECT 1 FROM accounts a WHERE a.account_id=m.payer_account_id
                  AND a.account_type='PERSONAL' AND a.owner_uuid_bin=m.payer_uuid_bin AND a.is_archived=0)
                """, approve, approve, approve, approve, approve, approve, id, player.toString()) != 1)
            throw conflict();
    }

    static String text(String value, int max) {
        if (value == null
                || value.isBlank()
                || value.length() > max
                || value.chars().anyMatch(Character::isISOControl)) throw invalid();
        return value.strip();
    }

    static void requestId(String key) {
        if (key == null || !key.matches("[!-~]{1,100}")) throw invalid();
    }

    static ApiException invalid() {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "INVALID_BODY", "Check the request fields and idempotency key.");
    }

    static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "This key cannot perform that operation.");
    }

    static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Record not found.");
    }

    static ApiException conflict() {
        return new ApiException(HttpStatus.CONFLICT, "CONFLICT", "Check the current state and request key.");
    }
}
