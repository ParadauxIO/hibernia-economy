package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.ApiKeyMapper;
import io.paradaux.treasuryrestapi.mapper.LedgerMapper;
import io.paradaux.treasuryrestapi.mapper.OversightMapper;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.KeyType;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OversightService {
    private final FeatureFlagService flags;
    private final OversightMapper mapper;
    private final ApiKeyMapper keys;
    private final LedgerMapper ledger;

    public OversightService(FeatureFlagService flags, OversightMapper mapper, ApiKeyMapper keys, LedgerMapper ledger) {
        this.flags = flags;
        this.mapper = mapper;
        this.keys = keys;
        this.ledger = ledger;
    }

    public record Intervention(String expected, String next, String reason) {}

    public record Limits(Integer revision, String payment, String daily, String reason) {}

    @Transactional
    public void intervene(VerifiedToken token, UUID actor, long id, Intervention change) {
        AdminScope.require(token);
        flags.requireEnabled("business.direct_debits");
        String from = change.expected();
        String to = change.next();
        if (actor == null
                || from == null
                || !(("HELD".equals(to) && from.equals("ACTIVE"))
                        || ("ACTIVE".equals(to) && from.equals("HELD"))
                        || ("CANCELLED".equals(to)
                                && Set.of("PENDING", "ACTIVE", "HELD", "SUSPENDED")
                                        .contains(from)))) {
            throw invalid();
        }
        String reason = reason(change.reason());
        if (mapper.transition(id, from, to, actor.toString()) != 1) throw conflict();
        mapper.logChange(id, from, to, actor.toString(), reason);
    }

    @Transactional
    public void limits(VerifiedToken token, UUID actor, long id, Limits change) {
        AdminScope.require(token);
        flags.requireEnabled("treasury.government_api_keys");
        if (actor == null || change.revision() == null || change.revision() < 0) throw invalid();
        String reason = reason(change.reason());
        BigDecimal payment = amount(change.payment());
        BigDecimal daily = amount(change.daily());
        var key = keys.findByKeyIdForUpdate(id);
        if (key == null || !KeyType.GOVERNMENT.matches(key.getKeyType()) || key.isRevoked()) throw conflict();
        ledger.ensurePolicy(id);
        if (mapper.limits(id, change.revision(), payment, daily) != 1) throw conflict();
        mapper.logLimits(id, actor.toString(), reason);
    }

    private static BigDecimal amount(String value) {
        if (value == null) throw invalid();
        if (value.isEmpty()) return null;
        if (!value.matches("[0-9]{1,17}([.][0-9]{1,2})?")) throw invalid();
        return new BigDecimal(value);
    }

    private static String reason(String text) {
        if (text == null || text.isBlank() || text.length() > 255) throw invalid();
        return text.strip();
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BODY", "Check the change, operator and reason.");
    }

    private static ApiException conflict() {
        return new ApiException(
                HttpStatus.CONFLICT, "STALE_STATE", "Record unavailable or changed. Refresh and review.");
    }
}
