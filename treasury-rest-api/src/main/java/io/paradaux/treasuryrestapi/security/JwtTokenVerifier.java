package io.paradaux.treasuryrestapi.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.paradaux.treasuryrestapi.mapper.ApiKeyMapper;
import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.model.ApiKey;
import io.paradaux.treasuryrestapi.service.FeatureFlagService;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Verification pipeline for JWT-based API keys.
 *
 * <ol>
 *   <li>Bearer header present — checked by the filter before calling this</li>
 *   <li>JWT parseable and signature valid (HS256)</li>
 *   <li>exp in the future</li>
 *   <li>kid parses as a positive integer</li>
 *   <li>Row exists in api_keys for kid</li>
 *   <li>api_keys.revoked = 0</li>
 *   <li>api_keys.jwt_id = jti</li>
 *   <li>type claim matches DB key_type (PERSONAL / BUSINESS / GOVERNMENT)</li>
 *   <li>Scoped claim present: {@code acc} for PERSONAL/GOVERNMENT, {@code firm} for BUSINESS</li>
 *   <li>GOVERNMENT only, while {@code treasury.government_key_access_check} is on: the key owner
 *       can currently spend from the key's account</li>
 *   <li>PERSONAL and BUSINESS, while {@code treasury.key_owner_relationship_check} is on: the key
 *       owner still holds the account (personal) or is the firm's active proprietor (business)</li>
 * </ol>
 */
@Component
public class JwtTokenVerifier {

    private static final Logger log = LoggerFactory.getLogger(JwtTokenVerifier.class);

    private final SecretKey signingKey;
    private final FeatureFlagService flags;
    private final ApiKeyMapper apiKeyMapper;
    private final GovernmentKeyAccessMapper accessMapper;

    /**
     * Whether the consistency checks reject a token (true) or only log a warning (false).
     * Set to false to go back to report-only if a legitimate key starts failing.
     */
    private static final boolean ENFORCE = true;

    /** Release flag for the owner-access check on government keys (ADT-269); registered by V73, off by default. */
    static final String ACCESS_CHECK_FLAG = "treasury.government_key_access_check";

    /** Release flag for the owner-relationship check on personal and business keys; registered by V76, off by default. */
    static final String RELATIONSHIP_CHECK_FLAG = "treasury.key_owner_relationship_check";

    private static final int MAX_TRACKED_WARNINGS = 1024;
    private static final long WARN_INTERVAL_NANOS =
            java.time.Duration.ofHours(1).toNanos();

    private final boolean enforce;
    private final java.util.function.LongSupplier nanoClock;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastWarned =
            new java.util.concurrent.ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public JwtTokenVerifier(
            SecretKey signingKey,
            ApiKeyMapper apiKeyMapper,
            GovernmentKeyAccessMapper accessMapper,
            FeatureFlagService flags) {
        this(signingKey, apiKeyMapper, accessMapper, flags, ENFORCE, System::nanoTime);
    }

    JwtTokenVerifier(
            SecretKey signingKey,
            ApiKeyMapper apiKeyMapper,
            GovernmentKeyAccessMapper accessMapper,
            FeatureFlagService flags,
            boolean enforce,
            java.util.function.LongSupplier nanoClock) {
        this.signingKey = signingKey;
        this.flags = flags;
        this.apiKeyMapper = apiKeyMapper;
        this.accessMapper = accessMapper;
        this.enforce = enforce;
        this.nanoClock = nanoClock;
    }

    /**
     * A consistency check failed for {@code keyId}. Rejects the token when enforcing;
     * otherwise logs at most one WARN per key and check per hour (key id and check name
     * only, never token or claim values) and lets the request proceed.
     */
    private void mismatch(long keyId, String check, String message) {
        if (enforce) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", message);
        }
        if (shouldWarn(keyId, check)) {
            log.warn("Token consistency check failed (not enforced): keyId={} check={}", keyId, check);
        }
    }

    /** True at most once per key and check per hour. */
    private boolean shouldWarn(long keyId, String check) {
        long now = nanoClock.getAsLong();
        if (lastWarned.size() >= MAX_TRACKED_WARNINGS) lastWarned.clear();
        String id = keyId + ":" + check;
        Long previous = lastWarned.get(id);
        if (previous == null || now - previous >= WARN_INTERVAL_NANOS) {
            lastWarned.put(id, now);
            return true;
        }
        return false;
    }

    /**
     * A government key works only while its owner can spend from the key's account: the
     * account owner, a direct member or authorizer row, or a synced LuckPerms group
     * grant. Group membership counts only from rows the sync wrote in the last two
     * hours. When the sync has written nothing in that time and the account grants
     * access to a group, group membership can't be judged: the request is allowed and
     * one WARN per key and hour is logged (key id only). An account with no group grant
     * is always decided from ownership and direct rows.
     */
    private void requireOwnerAccess(long keyId, UUID ownerUuid, long accountId) {
        if (accessMapper.ownerCanSpend(accountId, ownerUuid)) return;
        if (!accessMapper.groupSyncFresh() && accessMapper.accountHasGroupGrant(accountId)) {
            if (shouldWarn(keyId, "group-sync-stale")) {
                log.warn(
                        "Group membership sync is stale; government key access not enforced for groups: keyId={}",
                        keyId);
            }
            return;
        }
        throw new TokenException(
                HttpStatus.FORBIDDEN,
                "KEY_OWNER_NO_ACCESS",
                "The owner of this key no longer has access to its account.");
    }

    /**
     * A personal key works only while its owner owns the key's account or holds a direct
     * member or authorizer row on it. A business key works only while its owner is the
     * active (not archived) proprietor of the key's firm, the rule that governs issuing
     * and rotating it. One indexed read per request; nothing is cached.
     */
    private void requireOwnerRelationship(String keyType, UUID ownerUuid, Long accountId, Long firmId) {
        boolean holds = switch (keyType) {
            case "PERSONAL" -> accountId == null || accessMapper.ownerOwnsAccount(accountId, ownerUuid);
            case "BUSINESS" -> firmId == null || accessMapper.ownerIsActiveProprietor(firmId, ownerUuid);
            default -> true;
        };
        if (!holds) {
            throw new TokenException(
                    HttpStatus.FORBIDDEN,
                    "KEY_OWNER_NO_ACCESS",
                    "The owner of this key no longer has access to its account.");
        }
    }

    public VerifiedToken verify(String token) {
        // Steps 2 & 3: parse, verify signature, check expiry
        Jws<Claims> jws;
        try {
            jws = Jwts.parser().verifyWith(signingKey).build().parseSignedClaims(token);
        } catch (ExpiredJwtException e) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "TOKEN_EXPIRED", "Token has expired.");
        } catch (JwtException | IllegalArgumentException e) {
            // jjwt signals some malformed input (null/blank compact string) with
            // IllegalArgumentException rather than a JwtException; both are a bad
            // token (401), never an unhandled 500.
            log.warn("JWT verification failed: [{}] {}", e.getClass().getSimpleName(), e.getMessage());
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token signature or format is invalid.");
        }

        Claims claims = jws.getPayload();

        // Step 4: kid parses as a positive integer
        String kidStr = jws.getHeader().getKeyId();
        long keyId;
        try {
            keyId = Long.parseLong(kidStr);
            if (keyId <= 0) throw new NumberFormatException("non-positive");
        } catch (NumberFormatException e) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token key ID is invalid.");
        }

        // Consistency checks on what this service mints: HS256, an expiry claim. Report-only
        // until ENFORCE is switched on (see below).
        if (!"HS256".equals(jws.getHeader().getAlgorithm())) {
            mismatch(keyId, "alg", "Token signature or format is invalid.");
        }
        if (claims.getExpiration() == null) {
            mismatch(keyId, "exp", "Token has no expiry.");
        }

        // Steps 5–7: single indexed DB read
        ApiKey apiKey = apiKeyMapper.findByKeyId(keyId);

        // Step 5: row must exist
        if (apiKey == null) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token key not found.");
        }

        // Step 6: revocation check (fast-path before jti check)
        if (apiKey.isRevoked()) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "TOKEN_REVOKED", "Token has been revoked.");
        }

        // Step 7: jti freshness — guards against old tokens after a reissue
        String jti = claims.getId();
        if (!apiKey.getJwtId().equals(jti)) {
            throw new TokenException(
                    HttpStatus.UNAUTHORIZED, "TOKEN_SUPERSEDED", "Token has been superseded by a newer issue.");
        }

        // Step 8: type claim must be present and match the DB record (defence in depth)
        String claimedType = claims.get("type", String.class);
        if (claimedType == null || !claimedType.equals(apiKey.getKeyType())) {
            log.warn("Key type mismatch: JWT type={} DB keyType={} keyId={}", claimedType, apiKey.getKeyType(), keyId);
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token key type is invalid.");
        }

        // Step 9: extract the subject (owner UUID) — must be present and parse.
        // A raw UUID.fromString on null/malformed throws unchecked, which would
        // bubble up as 500. Validate explicitly so malformed tokens are 401.
        String subjectStr = claims.getSubject();
        if (subjectStr == null || subjectStr.isBlank()) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token subject is missing.");
        }
        UUID ownerUuid;
        try {
            ownerUuid = UUID.fromString(subjectStr);
        } catch (IllegalArgumentException e) {
            throw new TokenException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token subject is not a valid UUID.");
        }
        // The signed subject should be the key row's owner: ledger initiators, webhook
        // ownership and acting-player attribution all derive from it.
        if (!ownerUuid.equals(apiKey.getOwnerUuid())) {
            mismatch(keyId, "sub", "Token subject does not match the issued key. Reissue the key.");
        }
        Long accountId = null;
        Long firmId = null;

        switch (claimedType) {
            case "PERSONAL", "GOVERNMENT" -> {
                Object accClaim = claims.get("acc");
                if (accClaim == null) {
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token is missing required 'acc' claim.");
                }
                if (!(accClaim instanceof Number n)) {
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token claim 'acc' must be a number.");
                }
                if ("GOVERNMENT".equals(claimedType)
                        && (!(accClaim instanceof Integer || accClaim instanceof Long)
                                || n.longValue() <= 0
                                || apiKey.getAccountId() == null
                                || apiKey.getFirmId() != null
                                || claims.get("firm") != null)) {
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED,
                            "INVALID_TOKEN",
                            "Government keys require exactly one persisted account scope.");
                }
                accountId = n.longValue();
                // Defence in depth: the signed acc claim must agree with the DB row.
                // A token can only carry a forged acc with the signing secret, but
                // pinning it to api_keys.account_id means a key whose scope changed
                // (or a misissued token) can never operate on a stale account.
                if (apiKey.getAccountId() != null && apiKey.getAccountId().longValue() != accountId) {
                    log.warn(
                            "Account claim mismatch: JWT acc={} DB account_id={} keyId={}",
                            accountId,
                            apiKey.getAccountId(),
                            keyId);
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED,
                            "INVALID_TOKEN",
                            "Token account claim does not match the issued key.");
                }
            }
            case "BUSINESS" -> {
                Object firmClaim = claims.get("firm");
                if (firmClaim == null) {
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token is missing required 'firm' claim.");
                }
                if (!(firmClaim instanceof Number n)) {
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token claim 'firm' must be a number.");
                }
                Object accClaim = claims.get("acc");
                if (accClaim != null) {
                    if (!(accClaim instanceof Integer || accClaim instanceof Long)
                            || ((Number) accClaim).longValue() <= 0) {
                        throw new TokenException(
                                HttpStatus.UNAUTHORIZED,
                                "INVALID_TOKEN",
                                "Token claim 'acc' must be a positive integer.");
                    }
                    accountId = ((Number) accClaim).longValue();
                }
                Long storedAccountId = apiKey.getAccountId() == null
                        ? null
                        : apiKey.getAccountId().longValue();
                if (!java.util.Objects.equals(accountId, storedAccountId)) {
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED,
                            "INVALID_TOKEN",
                            "Token account claim does not match the issued key.");
                }
                firmId = n.longValue();
                // Defence in depth: pin the signed firm claim to api_keys.firm_id.
                if (apiKey.getFirmId() != null && apiKey.getFirmId().longValue() != firmId) {
                    log.warn(
                            "Firm claim mismatch: JWT firm={} DB firm_id={} keyId={}",
                            firmId,
                            apiKey.getFirmId(),
                            keyId);
                    throw new TokenException(
                            HttpStatus.UNAUTHORIZED,
                            "INVALID_TOKEN",
                            "Token firm claim does not match the issued key.");
                }
            }
            case "SERVICE" -> {
                if (claims.get("acc") != null || claims.get("firm") != null) {
                    mismatch(keyId, "service-scope", "Service tokens carry no account or firm scope.");
                }
                // SERVICE/admin keys are not scoped to a single account or firm — they
                // carry neither an 'acc' nor a 'firm' claim. Authorisation for the admin
                // endpoints is enforced per-endpoint (requireServiceKey), not via a
                // scoped claim here. accountId/firmId stay null.
                //
                // SERVICE is the most powerful credential in the system, so leave a trail
                // of every use (ADT service-key-keytype-not-pinned) — an unexpected
                // SERVICE verification (e.g. an api_keys row whose key_type was flipped)
                // is then visible. INFO rather than WARN: the explorer uses a SERVICE key
                // on every admin call, so WARN would be noise that buries the signal.
                log.info("SERVICE token verified: keyId={} owner={}", keyId, ownerUuid);
            }
            default ->
                throw new TokenException(
                        HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Token has an unrecognised key type.");
        }

        if ("GOVERNMENT".equals(claimedType) && !flags.isEnabled("treasury.government_api_keys")) {
            throw new TokenException(HttpStatus.NOT_FOUND, "FEATURE_DISABLED", "This feature is unavailable.");
        }
        if ("GOVERNMENT".equals(claimedType)) {
            if (flags.isEnabled(ACCESS_CHECK_FLAG)) {
                requireOwnerAccess(
                        keyId, apiKey.getOwnerUuid(), apiKey.getAccountId().longValue());
            }
            apiKeyMapper.recordGovernmentUse(keyId);
        }
        if (("PERSONAL".equals(claimedType) || "BUSINESS".equals(claimedType))
                && flags.isEnabled(RELATIONSHIP_CHECK_FLAG)) {
            requireOwnerRelationship(claimedType, apiKey.getOwnerUuid(), accountId, firmId);
        }
        return new VerifiedToken(keyId, ownerUuid, claimedType, accountId, firmId);
    }
}
