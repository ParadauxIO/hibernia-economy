package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.mapper.ApiActivityMapper;
import io.paradaux.treasuryrestapi.security.ActingPlayer;
import io.paradaux.treasuryrestapi.security.AppCaller;
import io.paradaux.treasuryrestapi.security.ClientAddress;
import io.paradaux.treasuryrestapi.security.KeyType;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The only writer of the API activity record (ADT-313, wiki/developer-apps.md). Every method
 * reads the caller, route and address from the current request, does nothing outside one, and
 * does nothing, without touching a V79 table, while {@value #FLAG} is off.
 */
@Service
public class ApiActivityRecorder {

    public static final String FLAG = "treasury.api_activity_log";

    private static final Logger log = LoggerFactory.getLogger(ApiActivityRecorder.class);

    /** Request attribute: this request needs no separate "change" row. */
    private static final String COVERED = ApiActivityRecorder.class.getName() + ".covered";

    private static final int MAX_USER_AGENT = 255;
    private static final int MAX_ROUTE = 255;

    private final ApiActivityMapper mapper;
    private final FeatureFlagService flags;
    private final int maxBuffered;
    private final ConcurrentHashMap<Subject, Tally> buffer = new ConcurrentHashMap<>();
    private final AtomicLong dropped = new AtomicLong();

    private record Subject(String type, long id, String sourceIp) {}

    private record Tally(LocalDateTime firstSeen, LocalDateTime lastSeen, long requests) {
        Tally plus(Tally other) {
            return new Tally(
                    firstSeen.isBefore(other.firstSeen) ? firstSeen : other.firstSeen,
                    lastSeen.isAfter(other.lastSeen) ? lastSeen : other.lastSeen,
                    requests + other.requests);
        }
    }

    /** Who made the current request. */
    private record Caller(Long keyId, Long appId, Long credentialId, Long grantId, UUID authority, String sourceIp) {}

    @Autowired
    public ApiActivityRecorder(
            ApiActivityMapper mapper,
            FeatureFlagService flags,
            @Value("${treasury.activity.max-buffered-addresses:10000}") int maxBuffered) {
        this.mapper = mapper;
        this.flags = flags;
        this.maxBuffered = maxBuffered;
    }

    /**
     * Records a payment, in the payment's own transaction: a failure here rolls the payment
     * back.
     */
    public void recordPayment(long txnId) {
        if (!flags.isEnabled(FLAG)) return;
        HttpServletRequest request = currentRequest();
        if (request == null) return;
        Caller caller = caller(request);
        if (caller == null) return;
        insert(request, caller, 200, txnId);
        // Only a committed payment row stands in for the request's "change" row.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    request.setAttribute(COVERED, Boolean.TRUE);
                }
            });
        } else {
            request.setAttribute(COVERED, Boolean.TRUE);
        }
    }

    /** The current request replayed an earlier payment, which already has its row. */
    public void recordReplay() {
        HttpServletRequest request = currentRequest();
        if (request != null) request.setAttribute(COVERED, Boolean.TRUE);
    }

    /**
     * Records any other non-GET request, after it finished. A failure is logged only. A
     * rate-limited request changed nothing and is only counted: a row for each would turn a
     * flood of requests into a flood of writes.
     */
    public void recordChange(int status) {
        if (status == 429) return;
        try {
            if (!flags.isEnabled(FLAG)) return;
            HttpServletRequest request = currentRequest();
            if (request == null || request.getAttribute(COVERED) != null) return;
            Caller caller = caller(request);
            if (caller == null) return;
            insert(request, caller, status, null);
        } catch (RuntimeException e) {
            log.warn("API activity could not be recorded: {}", e.toString());
        }
    }

    /** Counts an authenticated request against its key or app and address. Buffered. */
    public void countAddress() {
        if (!flags.isEnabled(FLAG)) return;
        HttpServletRequest request = currentRequest();
        if (request == null) return;
        Caller caller = caller(request);
        if (caller == null || caller.sourceIp() == null) return;
        Subject subject = caller.appId() != null
                ? new Subject("APP", caller.appId(), caller.sourceIp())
                : new Subject("KEY", caller.keyId(), caller.sourceIp());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        add(subject, new Tally(now, now, 1));
    }

    /** Writes the buffered address counts. */
    @PreDestroy
    @Scheduled(
            fixedDelayString = "${treasury.activity.flush-ms:30000}",
            initialDelayString = "${treasury.activity.flush-ms:30000}")
    public void flushAddressCounts() {
        if (buffer.isEmpty()) return;
        if (!flags.isEnabled(FLAG)) {
            buffer.clear();
            return;
        }
        List<Subject> subjects = new ArrayList<>(buffer.keySet());
        for (int i = 0; i < subjects.size(); i++) {
            Subject subject = subjects.get(i);
            Tally tally = buffer.remove(subject);
            if (tally == null) continue;
            try {
                mapper.addAddressUsage(
                        subject.type(),
                        subject.id(),
                        subject.sourceIp(),
                        tally.firstSeen(),
                        tally.lastSeen(),
                        tally.requests());
            } catch (RuntimeException e) {
                add(subject, tally);
                log.warn("API address counts could not be written; retrying later: {}", e.toString());
                break;
            }
        }
        long lost = dropped.getAndSet(0);
        if (lost > 0) log.warn("API address buffer was full; {} request(s) were not counted", lost);
    }

    /** The bound is approximate under concurrency: at most one extra entry per writing thread. */
    private void add(Subject subject, Tally tally) {
        if (buffer.size() >= maxBuffered && !buffer.containsKey(subject)) {
            dropped.addAndGet(tally.requests());
            return;
        }
        buffer.merge(subject, tally, Tally::plus);
    }

    private void insert(HttpServletRequest request, Caller caller, int outcome, Long txnId) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        mapper.insertActivity(
                caller.keyId(),
                caller.appId(),
                caller.credentialId(),
                caller.grantId(),
                caller.authority(),
                truncate(request.getMethod(), 8),
                // Never the raw URL, which can carry names and identifiers.
                pattern == null ? "unknown" : truncate(pattern.toString(), MAX_ROUTE),
                outcome,
                txnId,
                caller.sourceIp(),
                truncate(request.getHeader("User-Agent"), MAX_USER_AGENT));
    }

    private static Caller caller(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        Object principal = authentication == null ? null : authentication.getPrincipal();
        if (principal instanceof VerifiedToken token) {
            UUID authority = token.keyType() == KeyType.SERVICE ? actingPlayer(request, token) : token.ownerUuid();
            return new Caller(token.keyId(), null, null, null, authority, ClientAddress.resolve(request, principal));
        }
        if (principal instanceof AppCaller app) {
            return new Caller(
                    null,
                    app.appId(),
                    app.credentialId(),
                    app.grantId(),
                    app.approverUuid(),
                    ClientAddress.resolve(request, principal));
        }
        return null;
    }

    private static UUID actingPlayer(HttpServletRequest request, VerifiedToken token) {
        UUID validated = ActingPlayer.of(request).orElse(null);
        if (validated != null) return validated;
        try {
            return ActingPlayer.resolve(token, request.getHeader(ActingPlayer.HEADER))
                    .orElse(null);
        } catch (io.paradaux.treasuryrestapi.exception.ApiException malformed) {
            return null;
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest()
                : null;
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
