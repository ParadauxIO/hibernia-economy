package io.paradaux.treasuryrestapi.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jsonwebtoken.Jwts;
import io.paradaux.common.JwtKeys;
import io.paradaux.treasuryrestapi.mapper.ApiKeyMapper;
import io.paradaux.treasuryrestapi.mapper.GovernmentKeyAccessMapper;
import io.paradaux.treasuryrestapi.model.ApiKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import java.util.function.Consumer;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * Unit tests for the JWT verification pipeline — the security core that gates every
 * endpoint. No Spring, no DB: the {@link ApiKeyMapper} is a hand-rolled stub so each
 * pipeline step can be exercised in isolation. The signing key is derived exactly as
 * {@code JwtConfig} does (SHA-256 of the secret), and tokens are minted the same way
 * {@code AuthService} mints them, so these tokens are byte-for-byte what production
 * verifies.
 */
class JwtTokenVerifierTest {

    private static final SecretKey KEY =
            deriveKey("test-jwt-secret-32-or-more-characters-of-deterministic-fixture-data");
    private static final SecretKey WRONG_KEY =
            deriveKey("a-totally-different-secret-of-sufficient-length-for-hs256-xx");

    private static final long KID = 7L;
    private static final UUID OWNER = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
    private static final String JTI = "a8098c1a-f86e-11da-bd1a-00112444be1e";
    private static final long ACC = 42L;
    private static final long FIRM = 9L;

    private static io.paradaux.treasuryrestapi.service.FeatureFlagService enabledFlags() {
        var flags = org.mockito.Mockito.mock(io.paradaux.treasuryrestapi.service.FeatureFlagService.class);
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_api_keys"))
                .thenReturn(true);
        return flags;
    }

    @Test
    void governmentFlagCanDisableAnAlreadyIssuedToken() {
        var flags = enabledFlags();
        ApiKey key = personalKey();
        key.setKeyType("GOVERNMENT");
        var verifier = new JwtTokenVerifier(KEY, stub(id -> key), noAccessMapper(), flags);
        String token = baseBuilder("GOVERNMENT", b -> b.claim("acc", ACC))
                .signWith(KEY)
                .compact();
        assertThat(verifier.verify(token).keyType()).isEqualTo(KeyType.GOVERNMENT);
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_api_keys"))
                .thenReturn(false);
        TokenException disabled = catchThrowableOfType(TokenException.class, () -> verifier.verify(token));
        assertThat(disabled.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(disabled.getErrorCode()).isEqualTo("FEATURE_DISABLED");
        org.mockito.Mockito.when(flags.isEnabled("treasury.government_api_keys"))
                .thenReturn(true);
        assertThat(verifier.verify(token).accountId()).isEqualTo(ACC);
    }

    private static final String ACCESS_FLAG = "treasury.government_key_access_check";

    private static ApiKey governmentKey() {
        ApiKey key = personalKey();
        key.setKeyType("GOVERNMENT");
        return key;
    }

    private static String governmentToken() {
        return baseBuilder("GOVERNMENT", b -> b.claim("acc", ACC)).signWith(KEY).compact();
    }

    /** A verifier with the access-check flag set as given and the given access mapper. */
    private JwtTokenVerifier accessVerifier(boolean checkOn, GovernmentKeyAccessMapper access) {
        var flags = enabledFlags();
        org.mockito.Mockito.when(flags.isEnabled(ACCESS_FLAG)).thenReturn(checkOn);
        ApiKey key = governmentKey();
        return new JwtTokenVerifier(KEY, stub(keyId -> keyId == KID ? key : null), access, flags);
    }

    private static GovernmentKeyAccessMapper access(boolean canSpend, boolean syncFresh) {
        return access(canSpend, syncFresh, true);
    }

    private static GovernmentKeyAccessMapper access(boolean canSpend, boolean syncFresh, boolean groupGrant) {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        org.mockito.Mockito.when(mapper.ownerCanSpend(ACC, OWNER)).thenReturn(canSpend);
        org.mockito.Mockito.when(mapper.groupSyncFresh()).thenReturn(syncFresh);
        org.mockito.Mockito.when(mapper.accountHasGroupGrant(ACC)).thenReturn(groupGrant);
        return mapper;
    }

    @Test
    void governmentKeyIsAcceptedWhileItsOwnerCanSpendFromTheAccount() {
        var mapper = access(true, true);
        assertThat(accessVerifier(true, mapper).verify(governmentToken()).accountId())
                .isEqualTo(ACC);
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never()).groupSyncFresh();
    }

    @Test
    void governmentKeyIsRefusedWith403WhenItsOwnerCannotSpendFromTheAccount() {
        JwtTokenVerifier verifier = accessVerifier(true, access(false, true));
        TokenException ex = catchThrowableOfType(TokenException.class, () -> verifier.verify(governmentToken()));
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getErrorCode()).isEqualTo("KEY_OWNER_NO_ACCESS");
        assertThat(ex.getMessage()).isEqualTo("The owner of this key no longer has access to its account.");
    }

    @Test
    void governmentKeyIsNotCheckedWhileTheAccessFlagIsOff() {
        var mapper = access(false, true);
        assertThat(accessVerifier(false, mapper).verify(governmentToken()).accountId())
                .isEqualTo(ACC);
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    @Test
    void governmentKeyIsAcceptedAndWarnedOnceWhileTheGroupSyncIsStale() {
        JwtTokenVerifier verifier = accessVerifier(true, access(false, false));
        var warnings = captureWarnings(() -> {
            assertThat(verifier.verify(governmentToken()).accountId()).isEqualTo(ACC);
            assertThat(verifier.verify(governmentToken()).accountId()).isEqualTo(ACC);
        });
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("keyId=" + KID);
    }

    @Test
    void staleGroupSyncStillRefusesWhenTheAccountGrantsNoGroup() {
        JwtTokenVerifier verifier = accessVerifier(true, access(false, false, false));
        TokenException ex = catchThrowableOfType(TokenException.class, () -> verifier.verify(governmentToken()));
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getErrorCode()).isEqualTo("KEY_OWNER_NO_ACCESS");
    }

    @Test
    void ownerAccessIsCheckedOnlyForGovernmentKeys() {
        var flags = enabledFlags();
        org.mockito.Mockito.when(flags.isEnabled(ACCESS_FLAG)).thenReturn(true);
        var mapper = access(false, true);
        ApiKey personal = personalKey();
        ApiKey business = businessKey();
        ApiKey service = serviceKey();
        assertThat(new JwtTokenVerifier(KEY, stub(id -> personal), mapper, flags)
                        .verify(baseBuilder("PERSONAL", b -> b.claim("acc", ACC))
                                .signWith(KEY)
                                .compact())
                        .keyType())
                .isEqualTo(KeyType.PERSONAL);
        assertThat(new JwtTokenVerifier(KEY, stub(id -> business), mapper, flags)
                        .verify(businessToken(b -> {}))
                        .keyType())
                .isEqualTo(KeyType.BUSINESS);
        assertThat(new JwtTokenVerifier(KEY, stub(id -> service), mapper, flags)
                        .verify(baseBuilder("SERVICE", b -> {}).signWith(KEY).compact())
                        .keyType())
                .isEqualTo(KeyType.SERVICE);
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    private static final String RELATIONSHIP_FLAG = "treasury.key_owner_relationship_check";

    private JwtTokenVerifier relationshipVerifier(boolean checkOn, ApiKey key, GovernmentKeyAccessMapper access) {
        var flags = enabledFlags();
        org.mockito.Mockito.when(flags.isEnabled(RELATIONSHIP_FLAG)).thenReturn(checkOn);
        return new JwtTokenVerifier(KEY, stub(id -> key), access, flags);
    }

    private static String personalAccountToken() {
        return baseBuilder("PERSONAL", b -> b.claim("acc", ACC)).signWith(KEY).compact();
    }

    @Test
    void personalKeyIsAcceptedWhileItsOwnerHoldsTheAccount() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        org.mockito.Mockito.when(mapper.ownerHoldsAccountDirectly(ACC, OWNER)).thenReturn(true);
        assertThat(relationshipVerifier(true, personalKey(), mapper)
                        .verify(personalAccountToken())
                        .accountId())
                .isEqualTo(ACC);
    }

    @Test
    void personalKeyIsRefusedWith403WhenItsOwnerNoLongerHoldsTheAccount() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        JwtTokenVerifier verifier = relationshipVerifier(true, personalKey(), mapper);
        TokenException ex = catchThrowableOfType(TokenException.class, () -> verifier.verify(personalAccountToken()));
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getErrorCode()).isEqualTo("KEY_OWNER_NO_ACCESS");
    }

    @Test
    void personalKeyIsNotCheckedWhileTheRelationshipFlagIsOff() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        assertThat(relationshipVerifier(false, personalKey(), mapper)
                        .verify(personalAccountToken())
                        .keyType())
                .isEqualTo(KeyType.PERSONAL);
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    @Test
    void businessKeyIsAcceptedWhileItsOwnerIsTheActiveProprietor() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        org.mockito.Mockito.when(mapper.ownerIsActiveProprietor(FIRM, OWNER)).thenReturn(true);
        assertThat(relationshipVerifier(true, businessKey(), mapper)
                        .verify(businessToken(b -> {}))
                        .firmId())
                .isEqualTo(FIRM);
    }

    @Test
    void businessKeyIsRefusedWith403WhenItsOwnerIsNotTheActiveProprietor() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        JwtTokenVerifier verifier = relationshipVerifier(true, businessKey(), mapper);
        TokenException ex = catchThrowableOfType(TokenException.class, () -> verifier.verify(businessToken(b -> {})));
        assertThat(ex).isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ex.getErrorCode()).isEqualTo("KEY_OWNER_NO_ACCESS");
    }

    @Test
    void businessKeyIsNotCheckedWhileTheRelationshipFlagIsOff() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        assertThat(relationshipVerifier(false, businessKey(), mapper)
                        .verify(businessToken(b -> {}))
                        .keyType())
                .isEqualTo(KeyType.BUSINESS);
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    @Test
    void relationshipFlagDoesNotAffectServiceKeys() {
        var mapper = org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
        assertThat(relationshipVerifier(true, serviceKey(), mapper)
                        .verify(baseBuilder("SERVICE", b -> {}).signWith(KEY).compact())
                        .keyType())
                .isEqualTo(KeyType.SERVICE);
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    @Test
    void governmentTokenRequiresExactlyOnePersistedAccount() {
        ApiKey key = personalKey();
        key.setKeyType("GOVERNMENT");
        JwtTokenVerifier verifier = verifierFor(key);
        String valid = baseBuilder("GOVERNMENT", b -> b.claim("acc", ACC))
                .signWith(KEY)
                .compact();
        assertThat(verifier.verify(valid).accountId()).isEqualTo(ACC);
        for (Object invalid : new Object[] {43, 42.5, 0, -1, "42"}) {
            assertInvalid(
                    verifier,
                    baseBuilder("GOVERNMENT", b -> b.claim("acc", invalid))
                            .signWith(KEY)
                            .compact(),
                    "INVALID_TOKEN");
        }
        assertInvalid(verifier, baseBuilder("GOVERNMENT", b -> {}).signWith(KEY).compact(), "INVALID_TOKEN");
        assertInvalid(
                verifier,
                baseBuilder("GOVERNMENT", b -> b.claim("acc", ACC).claim("firm", FIRM))
                        .signWith(KEY)
                        .compact(),
                "INVALID_TOKEN");
        key.setAccountId(null);
        assertInvalid(verifier, valid, "INVALID_TOKEN");
    }

    @Test
    void scopedBusinessToken_requiresExactPersistedAccountClaim() {
        ApiKey key = businessKey();
        key.setAccountId(42);
        JwtTokenVerifier verifier = verifierFor(key);
        VerifiedToken token = verifier.verify(businessToken(b -> b.claim("acc", 42)));
        assertThat(token.accountId()).isEqualTo(42L);
        assertThat(token.firmId()).isEqualTo(FIRM);
        assertInvalid(verifier, businessToken(b -> {}), "INVALID_TOKEN");
        assertInvalid(verifier, businessToken(b -> b.claim("acc", 43)), "INVALID_TOKEN");
        assertInvalid(verifier, businessToken(b -> b.claim("acc", "42")), "INVALID_TOKEN");
        assertInvalid(verifier, businessToken(b -> b.claim("acc", 42.5)), "INVALID_TOKEN");
        assertInvalid(verifierFor(businessKey()), businessToken(b -> b.claim("acc", 42)), "INVALID_TOKEN");
    }

    // ── happy paths ─────────────────────────────────────────────────────────────

    @Test
    void validPersonalToken_returnsVerifiedToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = personalToken(t -> {});

        VerifiedToken vt = verifier.verify(token);

        assertThat(vt.keyId()).isEqualTo(KID);
        assertThat(vt.ownerUuid()).isEqualTo(OWNER);
        assertThat(vt.keyType()).isEqualTo(KeyType.PERSONAL);
        assertThat(vt.accountId()).isEqualTo(ACC);
        assertThat(vt.firmId()).isNull();
    }

    @Test
    void validBusinessToken_returnsFirmScopedVerifiedToken() {
        JwtTokenVerifier verifier = verifierFor(businessKey());
        String token = businessToken(t -> {});

        VerifiedToken vt = verifier.verify(token);

        assertThat(vt.keyType()).isEqualTo(KeyType.BUSINESS);
        assertThat(vt.firmId()).isEqualTo(FIRM);
        assertThat(vt.accountId()).isNull();
    }

    @Test
    void tokenMintedWithJwtKeysBase64Derivation_verifiesEndToEnd() {
        // Cross-language auth-boundary guard (ADT no-crosslang-token-roundtrip-test):
        // the mint side (treasury-api-plugin) and this verify side both derive the HMAC
        // key from the SAME io.paradaux.common.JwtKeys. Exercise the production-recommended
        // base64: secret end-to-end so a derivation regression can't pass while silently
        // breaking every API key. (The other tests use the legacy SHA-256 fixture key.)
        String base64Secret = "base64:"
                + Base64.getEncoder()
                        .encodeToString(
                                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)); // 32 bytes
        SecretKey sharedKey = JwtKeys.deriveHmacKey(base64Secret);

        JwtTokenVerifier verifier = new JwtTokenVerifier(
                sharedKey, stub(keyId -> keyId == KID ? personalKey() : null), noAccessMapper(), enabledFlags());
        String token = baseBuilder("PERSONAL", b -> b.claim("acc", ACC))
                .signWith(sharedKey, Jwts.SIG.HS256)
                .compact();

        VerifiedToken vt = verifier.verify(token);
        assertThat(vt.keyType()).isEqualTo(KeyType.PERSONAL);
        assertThat(vt.accountId()).isEqualTo(ACC);
    }

    // ── F5: scoped-claim must agree with the DB row (defence in depth) ───────────

    @Test
    void accClaimNotMatchingDbAccount_rejected() {
        JwtTokenVerifier verifier = verifierFor(personalKey()); // DB account_id = 42
        String token = personalToken(b -> b.claim("acc", 99)); // token says 99

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void firmClaimNotMatchingDbFirm_rejected() {
        JwtTokenVerifier verifier = verifierFor(businessKey()); // DB firm_id = 9
        String token = businessToken(b -> b.claim("firm", 8)); // token says 8

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    // ── signature / parse / expiry ──────────────────────────────────────────────

    @Test
    void badSignature_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = baseBuilder("PERSONAL", b -> b.claim("acc", ACC))
                .signWith(WRONG_KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void unsignedToken_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        // alg:none — no signWith. parseSignedClaims must refuse it.
        String token = baseBuilder("PERSONAL", b -> b.claim("acc", ACC)).compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    /** jjwt throws IllegalArgumentException (not JwtException) for these; still a 401. */
    @Test
    void blankOrNullToken_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());

        assertInvalid(verifier, "", "INVALID_TOKEN");
        assertInvalid(verifier, "   ", "INVALID_TOKEN");
        assertInvalid(verifier, null, "INVALID_TOKEN");
    }

    @Test
    void expiredToken_rejectedAsTokenExpired() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        Instant past = Instant.now().minus(10, ChronoUnit.DAYS);
        String token = Jwts.builder()
                .header()
                .add("kid", String.valueOf(KID))
                .and()
                .subject(OWNER.toString())
                .claim("type", "PERSONAL")
                .claim("acc", ACC)
                .id(JTI)
                .issuedAt(Date.from(past.minus(1, ChronoUnit.DAYS)))
                .expiration(Date.from(past))
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "TOKEN_EXPIRED");
    }

    // ── kid header ──────────────────────────────────────────────────────────────

    @Test
    void missingKid_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = Jwts.builder()
                .subject(OWNER.toString())
                .claim("type", "PERSONAL")
                .claim("acc", ACC)
                .id(JTI)
                .issuedAt(Date.from(Instant.now()))
                .expiration(future())
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void nonNumericKid_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = baseBuilder("PERSONAL", b -> b.claim("acc", ACC), "not-a-number")
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void nonPositiveKid_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = baseBuilder("PERSONAL", b -> b.claim("acc", ACC), "0")
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    // ── DB-row checks (steps 5–7) ───────────────────────────────────────────────

    @Test
    void keyNotFoundInDb_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier =
                new JwtTokenVerifier(KEY, stub(keyId -> null), noAccessMapper(), enabledFlags()); // no row
        String token = personalToken(t -> {});

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void revokedKey_rejectedAsTokenRevoked() {
        ApiKey revoked = personalKey();
        revoked.setRevoked(true);
        JwtTokenVerifier verifier = verifierFor(revoked);
        String token = personalToken(t -> {});

        assertInvalid(verifier, token, "TOKEN_REVOKED");
    }

    @Test
    void supersededJti_rejectedAsTokenSuperseded() {
        ApiKey key = personalKey();
        key.setJwtId(UUID.randomUUID().toString()); // DB jti rotated away
        JwtTokenVerifier verifier = verifierFor(key);
        String token = personalToken(t -> {}); // old jti

        assertInvalid(verifier, token, "TOKEN_SUPERSEDED");
    }

    // ── type claim (step 8) ─────────────────────────────────────────────────────

    @Test
    void typeClaimNotMatchingDb_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(businessKey()); // DB key_type = BUSINESS
        String token = personalToken(t -> {}); // token says PERSONAL

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void missingTypeClaim_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = Jwts.builder()
                .header()
                .add("kid", String.valueOf(KID))
                .and()
                .subject(OWNER.toString())
                .claim("acc", ACC)
                .id(JTI) // no type
                .issuedAt(Date.from(Instant.now()))
                .expiration(future())
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void unrecognisedType_rejectedAsInvalidToken() {
        ApiKey weird = personalKey();
        weird.setKeyType("WEIRD"); // matches token so step 8 passes
        JwtTokenVerifier verifier = verifierFor(weird);
        String token = baseBuilder("WEIRD", b -> b.claim("acc", ACC))
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    // ── subject / scoped claims (step 9) ────────────────────────────────────────

    @Test
    void missingSubject_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = Jwts.builder()
                .header()
                .add("kid", String.valueOf(KID))
                .and()
                .claim("type", "PERSONAL")
                .claim("acc", ACC)
                .id(JTI) // no subject
                .issuedAt(Date.from(Instant.now()))
                .expiration(future())
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void malformedSubjectUuid_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = Jwts.builder()
                .header()
                .add("kid", String.valueOf(KID))
                .and()
                .subject("not-a-uuid")
                .claim("type", "PERSONAL")
                .claim("acc", ACC)
                .id(JTI)
                .issuedAt(Date.from(Instant.now()))
                .expiration(future())
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void personalTokenMissingAcc_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = baseBuilder("PERSONAL", b -> {}) // no acc
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void accClaimNotANumber_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(personalKey());
        String token = baseBuilder("PERSONAL", b -> b.claim("acc", "forty-two"))
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    @Test
    void businessTokenMissingFirm_rejectedAsInvalidToken() {
        JwtTokenVerifier verifier = verifierFor(businessKey());
        String token = baseBuilder("BUSINESS", b -> {}) // no firm
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();

        assertInvalid(verifier, token, "INVALID_TOKEN");
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    // ── consistency checks: rejecting by default, warn-only when not enforced ────

    private static String noExpiryToken() {
        return Jwts.builder()
                .header()
                .add("kid", String.valueOf(KID))
                .and()
                .subject(OWNER.toString())
                .claim("type", "PERSONAL")
                .claim("acc", ACC)
                .id(JTI)
                .issuedAt(new Date())
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();
    }

    private static String otherSubjectToken() {
        return baseBuilder("PERSONAL", b -> b.claim("acc", ACC))
                .subject(UUID.randomUUID().toString())
                .signWith(KEY, Jwts.SIG.HS256)
                .compact();
    }

    private static ApiKey serviceKey() {
        ApiKey key = personalKey();
        key.setKeyType("SERVICE");
        key.setAccountId(null);
        return key;
    }

    private JwtTokenVerifier verifierFor(ApiKey key, boolean enforce, java.util.function.LongSupplier clock) {
        return new JwtTokenVerifier(
                KEY, stub(keyId -> keyId == KID ? key : null), noAccessMapper(), enabledFlags(), enforce, clock);
    }

    private static java.util.List<String> captureWarnings(Runnable action) {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(JwtTokenVerifier.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void missingExpiry_isAcceptedAndWarnsWithKeyIdAndCheckOnly() {
        JwtTokenVerifier verifier = verifierFor(personalKey(), false, System::nanoTime);
        String token = noExpiryToken();
        var warnings =
                captureWarnings(() -> assertThat(verifier.verify(token).keyId()).isEqualTo(KID));
        assertThat(warnings).singleElement().satisfies(w -> {
            assertThat(w).contains("keyId=" + KID).contains("check=exp");
            assertThat(w).doesNotContain(token).doesNotContain(OWNER.toString());
        });
    }

    @Test
    void subjectDifferingFromTheKeyOwner_isAcceptedAndWarns() {
        JwtTokenVerifier verifier = verifierFor(personalKey(), false, System::nanoTime);
        var warnings = captureWarnings(
                () -> assertThat(verifier.verify(otherSubjectToken()).keyId()).isEqualTo(KID));
        assertThat(warnings)
                .singleElement()
                .satisfies(w -> assertThat(w).contains("keyId=" + KID).contains("check=sub"));
    }

    @Test
    void serviceTokenCarryingAccountOrFirmScope_isAcceptedAndWarns() {
        JwtTokenVerifier verifier = verifierFor(serviceKey(), false, System::nanoTime);
        var warnings = captureWarnings(() -> {
            assertThat(verifier.verify(baseBuilder("SERVICE", b -> b.claim("acc", ACC))
                                    .signWith(KEY)
                                    .compact())
                            .keyType())
                    .isEqualTo(KeyType.SERVICE);
        });
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w).contains("check=service-scope"));
    }

    @Test
    void cleanTokens_doNotWarn() {
        assertThat(captureWarnings(() -> {
                    verifierFor(personalKey()).verify(personalToken(b -> {}));
                    verifierFor(serviceKey())
                            .verify(baseBuilder("SERVICE", b -> {})
                                    .signWith(KEY)
                                    .compact());
                }))
                .isEmpty();
    }

    @Test
    void repeatedMismatchesWarnOncePerKeyAndCheckPerHour() {
        var now = new java.util.concurrent.atomic.AtomicLong(1_000L);
        JwtTokenVerifier verifier = verifierFor(personalKey(), false, now::get);
        String token = otherSubjectToken();
        var warnings = captureWarnings(() -> {
            verifier.verify(token);
            verifier.verify(token);
            now.addAndGet(java.time.Duration.ofMinutes(61).toNanos());
            verifier.verify(token);
        });
        assertThat(warnings).hasSize(2);
    }

    @Test
    void defaultVerifier_rejectsMismatches() {
        assertInvalid(verifierFor(personalKey()), otherSubjectToken(), "INVALID_TOKEN");
        assertInvalid(verifierFor(personalKey()), noExpiryToken(), "INVALID_TOKEN");
    }

    @Test
    void enforced_rejectsEachMismatch() {
        assertInvalid(verifierFor(personalKey(), true, System::nanoTime), noExpiryToken(), "INVALID_TOKEN");
        assertInvalid(verifierFor(personalKey(), true, System::nanoTime), otherSubjectToken(), "INVALID_TOKEN");
        assertInvalid(
                verifierFor(serviceKey(), true, System::nanoTime),
                baseBuilder("SERVICE", b -> b.claim("firm", FIRM)).signWith(KEY).compact(),
                "INVALID_TOKEN");
    }

    private static void assertInvalid(JwtTokenVerifier verifier, String token, String expectedCode) {
        TokenException ex = catchThrowableOfType(TokenException.class, () -> verifier.verify(token));
        assertThat(ex).as("expected a TokenException").isNotNull();
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(ex.getErrorCode()).isEqualTo(expectedCode);
    }

    private JwtTokenVerifier verifierFor(ApiKey key) {
        return new JwtTokenVerifier(KEY, stub(keyId -> keyId == KID ? key : null), noAccessMapper(), enabledFlags());
    }

    /** An access mapper the verifier never reaches while the access-check flag is off. */
    private static GovernmentKeyAccessMapper noAccessMapper() {
        return org.mockito.Mockito.mock(GovernmentKeyAccessMapper.class);
    }

    /** Minimal hand-rolled ApiKeyMapper; only findByKeyId is exercised by the verifier. */
    private static ApiKeyMapper stub(java.util.function.LongFunction<ApiKey> byKeyId) {
        return new ApiKeyMapper() {
            @Override
            public void recordGovernmentUse(long id) {}

            @Override
            public ApiKey findByKeyId(long keyId) {
                return byKeyId.apply(keyId);
            }

            @Override
            public ApiKey findByKeyIdForUpdate(long keyId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int rotateKey(
                    long keyId, String jwtId, java.time.LocalDateTime issuedAt, java.time.LocalDateTime expiresAt) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int revoke(long keyId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int deactivateWebhooks(long keyId) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static ApiKey personalKey() {
        return ApiKey.builder()
                .keyId(KID)
                .keyType("PERSONAL")
                .ownerUuid(OWNER)
                .accountId((int) ACC)
                .firmId(null)
                .jwtId(JTI)
                .revoked(false)
                .build();
    }

    private static ApiKey businessKey() {
        return ApiKey.builder()
                .keyId(KID)
                .keyType("BUSINESS")
                .ownerUuid(OWNER)
                .accountId(null)
                .firmId((int) FIRM)
                .jwtId(JTI)
                .revoked(false)
                .build();
    }

    private static String personalToken(Consumer<io.jsonwebtoken.JwtBuilder> extra) {
        io.jsonwebtoken.JwtBuilder b = baseBuilder("PERSONAL", x -> x.claim("acc", ACC));
        extra.accept(b);
        return b.signWith(KEY, Jwts.SIG.HS256).compact();
    }

    private static String businessToken(Consumer<io.jsonwebtoken.JwtBuilder> extra) {
        io.jsonwebtoken.JwtBuilder b = baseBuilder("BUSINESS", x -> x.claim("firm", FIRM));
        extra.accept(b);
        return b.signWith(KEY, Jwts.SIG.HS256).compact();
    }

    private static io.jsonwebtoken.JwtBuilder baseBuilder(String type, Consumer<io.jsonwebtoken.JwtBuilder> scoped) {
        return baseBuilder(type, scoped, String.valueOf(KID));
    }

    private static io.jsonwebtoken.JwtBuilder baseBuilder(
            String type, Consumer<io.jsonwebtoken.JwtBuilder> scoped, String kid) {
        io.jsonwebtoken.JwtBuilder b = Jwts.builder()
                .header()
                .add("kid", kid)
                .and()
                .subject(OWNER.toString())
                .claim("type", type)
                .id(JTI)
                .issuedAt(Date.from(Instant.now()))
                .expiration(future());
        scoped.accept(b);
        return b;
    }

    private static Date future() {
        return Date.from(Instant.now().plus(180, ChronoUnit.DAYS));
    }

    private static SecretKey deriveKey(String secret) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            return io.jsonwebtoken.security.Keys.hmacShaKeyFor(bytes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
