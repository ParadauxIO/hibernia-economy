package io.paradaux.treasuryapi.services.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import io.paradaux.business.api.BusinessApi;
import io.paradaux.business.api.FirmApi;
import io.paradaux.common.JwtKeys;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import io.paradaux.treasuryapi.mappers.ApiKeyMapper;
import io.paradaux.treasuryapi.model.config.ApiConfiguration;
import io.paradaux.treasuryapi.model.economy.ApiKey;
import io.paradaux.treasuryapi.model.economy.KeyType;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

/**
 * Covers the security-critical JWT mint + key-derivation path (ADT-50): a minted
 * token must verify under the key derived from the configured secret and carry
 * the correct claims. A regression in signing or derivation would otherwise ship
 * silently — these keys are the credential for the whole REST surface.
 *
 * <p>Also pins the service-side authorization boundary (plugin-architecture/0005):
 * reissue/revoke enforce ownership/proprietorship regardless of caller.
 */
class ApiKeyServiceImplTest {

    private static final String SECRET = "test-secret-please-use-32-plus-characters-xx";

    private final ApiConfiguration config = new ApiConfiguration() {
        @Override
        public String getJwtSecret() {
            return SECRET;
        }
    };

    private final io.paradaux.treasury.api.TreasuryApi treasuryApi = mock(io.paradaux.treasury.api.TreasuryApi.class);

    private final io.paradaux.treasury.api.FeatureFlagApi flags = key -> true;

    private final BusinessApi businessApi = mock(BusinessApi.class);

    private ApiKeyServiceImpl service(ApiKeyMapper mapper) {
        return new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags);
    }

    /** In-memory ApiKeyMapper: insert assigns a key id the way the DB would. */
    private static ApiKeyMapper mapper(int generatedId) {
        return new ApiKeyMapper() {
            @Override
            public void insert(ApiKey k) {
                k.setKeyId(generatedId);
            }

            @Override
            public ApiKey findById(int keyId) {
                return null;
            }

            @Override
            public int reissue(int keyId, UUID ownerUuid, String jwtId, Instant issuedAt, Instant expiresAt) {
                return 1;
            }

            @Override
            public int revoke(int keyId) {
                return 0;
            }

            @Override
            public List<ApiKey> findByOwnerAndType(UUID ownerUuid, KeyType keyType) {
                return List.of();
            }

            @Override
            public List<ApiKey> findBusinessAccessibleByEmployee(UUID playerUuid) {
                return List.of();
            }

            @Override
            public List<ApiKey> findGovernmentByAccount(int accountId) {
                return List.of();
            }

            @Override
            public List<ApiKey> findBusinessForProprietor(UUID playerUuid) {
                return List.of();
            }
        };
    }

    @Test
    void disabledGovernmentKeysCannotBeIssuedOrReissuedButCanBeRevoked() {
        var mapper = mock(ApiKeyMapper.class);
        var disabled = new ApiKeyServiceImpl(
                mapper, config, businessApi, treasuryApi, io.paradaux.treasury.api.FeatureFlagApi.DISABLED);
        assertThrows(ConflictException.class, () -> disabled.issueGovernmentKey(42, UUID.randomUUID()));
        org.mockito.Mockito.verifyNoInteractions(mapper, treasuryApi);
        UUID owner = UUID.randomUUID();
        ApiKey key = personalKey(7, owner);
        key.setKeyType(KeyType.GOVERNMENT);
        key.setAccountId(42);
        when(mapper.findById(7)).thenReturn(key);
        assertThrows(ConflictException.class, () -> disabled.reissueKey(7, owner));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
        disabled.revokeKey(7, owner);
        verify(mapper).revoke(7);
        org.mockito.Mockito.verifyNoInteractions(treasuryApi);
    }

    @Test
    void governmentKey_isPinnedToActiveAccountAndRotationPreservesScope() {
        UUID owner = UUID.randomUUID();
        when(treasuryApi.getAccountById(42))
                .thenReturn(io.paradaux.treasury.model.economy.Account.builder()
                        .accountId(42)
                        .accountType(io.paradaux.treasury.model.economy.AccountType.GOVERNMENT)
                        .build());
        when(treasuryApi.canSpendFromAccount(owner, 42)).thenReturn(true);
        ApiKey issued = service(mapper(7)).issueGovernmentKey(42, owner);
        assertEquals(KeyType.GOVERNMENT, issued.getKeyType());
        assertEquals(42, issued.getAccountId());
        assertNull(issued.getFirmId());
        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(SECRET))
                .build()
                .parseSignedClaims(issued.getToken())
                .getPayload();
        assertEquals("GOVERNMENT", claims.get("type", String.class));
        assertEquals(42, claims.get("acc", Integer.class));
        assertNull(claims.get("firm"));
        ApiKeyMapper mapper = trackingMapper(issued);
        ApiKey rotated = service(mapper).reissueKey(7, owner);
        assertEquals(42, rotated.getAccountId());
        assertThrows(NoPermissionException.class, () -> service(mapper).reissueKey(7, UUID.randomUUID()));
        assertThrows(NoPermissionException.class, () -> service(mapper).revokeKey(7, UUID.randomUUID()));
        service(mapper).revokeKey(7, owner);
        verify(mapper).revoke(7);
    }

    @Test
    void governmentKeysRequireSpendAccessForIssueAndReissueButNotRevocation() {
        UUID owner = UUID.randomUUID();
        when(treasuryApi.getAccountById(42))
                .thenReturn(io.paradaux.treasury.model.economy.Account.builder()
                        .accountId(42)
                        .accountType(io.paradaux.treasury.model.economy.AccountType.GOVERNMENT)
                        .build());
        ApiKey key = personalKey(7, owner);
        key.setKeyType(KeyType.GOVERNMENT);
        key.setAccountId(42);
        ApiKeyMapper mapper = trackingMapper(key);
        var service = service(mapper);
        assertThrows(NoPermissionException.class, () -> service.issueGovernmentKey(42, owner));
        assertThrows(NoPermissionException.class, () -> service.reissueKey(7, owner));
        service.revokeKey(7, owner);
        verify(mapper, org.mockito.Mockito.times(2)).findById(7);
        verify(mapper).revoke(7);
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void governmentRotationRejectsArchivedAccountAndRevokedKey() {
        UUID owner = UUID.randomUUID();
        ApiKey key = personalKey(7, owner);
        key.setKeyType(KeyType.GOVERNMENT);
        key.setAccountId(42);
        when(treasuryApi.getAccountById(42))
                .thenReturn(io.paradaux.treasury.model.economy.Account.builder()
                        .accountId(42)
                        .accountType(io.paradaux.treasury.model.economy.AccountType.GOVERNMENT)
                        .isArchived(true)
                        .build());
        ApiKeyMapper mapper = trackingMapper(key);
        assertThrows(NoPermissionException.class, () -> service(mapper).reissueKey(7, owner));
        key.setRevoked(true);
        assertThrows(ConflictException.class, () -> service(mapper).reissueKey(7, owner));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
        verify(treasuryApi, never()).canSpendFromAccount(owner, 42);
        // Revocation remains available even after the account is archived.
        service(mapper).revokeKey(7, owner);
        verify(mapper).revoke(7);
    }

    @Test
    void governmentKey_rejectsMissingWrongTypeAndArchivedAccountsBeforeInsert() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        assertThrows(NoPermissionException.class, () -> service(mapper).issueGovernmentKey(42, UUID.randomUUID()));
        for (var type : io.paradaux.treasury.model.economy.AccountType.values()) {
            when(treasuryApi.getAccountById(42))
                    .thenReturn(io.paradaux.treasury.model.economy.Account.builder()
                            .accountId(42)
                            .accountType(type)
                            .isArchived(type == io.paradaux.treasury.model.economy.AccountType.GOVERNMENT)
                            .build());
            assertThrows(NoPermissionException.class, () -> service(mapper).issueGovernmentKey(42, UUID.randomUUID()));
        }
        verify(treasuryApi, never()).canSpendFromAccount(org.mockito.ArgumentMatchers.any(), anyInt());
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    @Test
    void scopedBusinessKey_persistsAndRotatesBothScopes() {
        UUID owner = UUID.randomUUID();
        FirmApi firms = mock(FirmApi.class);
        when(businessApi.firms()).thenReturn(firms);
        when(firms.isProprietor(3, owner)).thenReturn(true);
        var firm = new io.paradaux.business.model.Firm(3, null, null, null, null, 6, null, null, null);
        when(firms.getFirmByAccountId(7)).thenReturn(firm);
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        var service = service(mapper);
        ApiKey key = service.issueBusinessKey(3, 7, owner);
        verify(mapper).insert(key);
        assertEquals(7, key.getAccountId());
        assertEquals(3, key.getFirmId());
        when(mapper.findById(key.getKeyId())).thenReturn(key);
        when(mapper.reissue(
                        org.mockito.ArgumentMatchers.anyInt(),
                        org.mockito.ArgumentMatchers.eq(owner),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(1);
        for (String token : List.of(
                key.getToken(), service.reissueKey(key.getKeyId(), owner).getToken())) {
            Claims claims = Jwts.parser()
                    .verifyWith(deriveKey(SECRET))
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            assertEquals(7, claims.get("acc", Integer.class));
            assertEquals(3, claims.get("firm", Integer.class));
        }
        when(firms.getFirmByAccountId(7)).thenReturn(null);
        assertThrows(NoPermissionException.class, () -> service.reissueKey(key.getKeyId(), owner));
    }

    @Test
    void scopedBusinessKey_rejectsOutsidersAndUnlinkedAccountsWithoutIssuing() {
        UUID owner = UUID.randomUUID();
        FirmApi firms = mock(FirmApi.class);
        when(businessApi.firms()).thenReturn(firms);
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        var service = service(mapper);
        assertThrows(NoPermissionException.class, () -> service.issueBusinessKey(3, 7, owner));
        when(firms.isProprietor(3, owner)).thenReturn(true);
        assertThrows(NoPermissionException.class, () -> service.issueBusinessKey(3, 7, owner));
        var otherFirm = new io.paradaux.business.model.Firm(4, null, null, null, null, null, null, null, null);
        when(firms.getFirmByAccountId(7)).thenReturn(otherFirm);
        assertThrows(NoPermissionException.class, () -> service.issueBusinessKey(3, 7, owner));
        otherFirm = new io.paradaux.business.model.Firm(3, null, null, null, null, null, true, null, null);
        when(firms.getFirmByAccountId(7)).thenReturn(otherFirm);
        assertThrows(NoPermissionException.class, () -> service.issueBusinessKey(3, 7, owner));
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void issuePersonalKey_mintsTokenVerifiableWithDerivedKey_carryingClaims() {
        UUID owner = UUID.randomUUID();
        ApiKey key = service(mapper(42)).issuePersonalKey(7, owner);

        assertNotNull(key.getToken(), "mint must return the one-time token");
        assertNotNull(key.getJwtId());
        assertEquals(42, key.getKeyId());

        Jws<Claims> jws = Jwts.parser().verifyWith(deriveKey(SECRET)).build().parseSignedClaims(key.getToken());
        Claims claims = jws.getPayload();
        assertEquals("PERSONAL", claims.get("type", String.class));
        assertEquals(7, claims.get("acc", Integer.class));
        assertNull(claims.get("firm"), "personal key must not carry a firm claim");
        assertEquals(owner.toString(), claims.getSubject());
        assertEquals(key.getJwtId(), claims.getId(), "jti claim must match the stored jwt_id");
        assertEquals("42", jws.getHeader().get("kid"), "kid header must be the key id");
    }

    @Test
    void issueBusinessKey_carriesFirmClaim_notAccount() {
        UUID proprietor = UUID.randomUUID();
        stubFirm(3, proprietor, false);
        ApiKey key = service(mapper(9)).issueBusinessKey(3, proprietor);

        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(SECRET))
                .build()
                .parseSignedClaims(key.getToken())
                .getPayload();
        assertEquals("BUSINESS", claims.get("type", String.class));
        assertEquals(3, claims.get("firm", Integer.class));
        assertNull(claims.get("acc"), "business key must not carry an account claim");
    }

    @Test
    void issueBusinessKey_refusesNonProprietor_andArchivedFirm_withoutInserting() {
        UUID proprietor = UUID.randomUUID();
        stubFirm(3, proprietor, false);
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);

        assertThrows(NoPermissionException.class, () -> service(mapper).issueBusinessKey(3, UUID.randomUUID()));

        stubFirm(3, proprietor, true);
        assertThrows(NoPermissionException.class, () -> service(mapper).issueBusinessKey(3, proprietor));
        org.mockito.Mockito.verifyNoInteractions(mapper);
    }

    @Test
    void reissueKey_firmWide_refusesArchivedFirm_neverWritesReissue() {
        UUID proprietor = UUID.randomUUID();
        stubFirm(7, proprietor, true);
        ApiKeyMapper mapper = trackingMapper(businessKey(1, 7));

        assertThrows(
                NoPermissionException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).reissueKey(1, proprietor));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void listBusinessKeysForProprietor_queriesTheProprietorJoin() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        UUID owner = UUID.randomUUID();
        ApiKey inherited = new ApiKey();
        when(mapper.findBusinessForProprietor(owner)).thenReturn(List.of(inherited));

        assertEquals(List.of(inherited), service(mapper).listBusinessKeysForProprietor(owner));
        verify(mapper).findBusinessForProprietor(owner);
        verifyNoMoreInteractions(mapper);
    }

    private FirmApi stubFirm(int firmId, UUID proprietor, boolean archived) {
        FirmApi firms = mock(FirmApi.class);
        when(businessApi.firms()).thenReturn(firms);
        when(firms.isProprietor(firmId, proprietor)).thenReturn(true);
        when(firms.getFirmById(firmId))
                .thenReturn(new io.paradaux.business.model.Firm(
                        firmId, null, null, null, null, null, archived, null, null));
        return firms;
    }

    @Test
    void mintedTokenFailsVerificationUnderADifferentSecret() {
        ApiKey key = service(mapper(1)).issuePersonalKey(1, UUID.randomUUID());
        assertThrows(
                Exception.class,
                () -> Jwts.parser()
                        .verifyWith(deriveKey("a-totally-different-secret-32-plus-chars"))
                        .build()
                        .parseSignedClaims(key.getToken()));
    }

    @Test
    void reissueKey_rejectsRevokedKey_revocationIsTerminal() {
        // ADT-110: a deliberately-revoked credential must not be resurrected by reissue.
        UUID owner = UUID.randomUUID();
        ApiKey revoked = new ApiKey();
        revoked.setKeyId(5);
        revoked.setKeyType(KeyType.PERSONAL);
        revoked.setOwnerUuid(owner);
        revoked.setRevoked(true);
        assertThrows(
                ConflictException.class,
                () -> new ApiKeyServiceImpl(mapperReturning(revoked, 1), config, businessApi, treasuryApi, flags)
                        .reissueKey(5, owner));
    }

    @Test
    void reissueKey_rejectsWhenUpdateAffectsNoRows_revokedBetweenReadAndWrite() {
        // The mapper's `AND revoked = 0` guard yields 0 rows if the key was revoked
        // after the read; the service must reject rather than mint an unusable token.
        UUID owner = UUID.randomUUID();
        ApiKey active = new ApiKey();
        active.setKeyId(6);
        active.setKeyType(KeyType.PERSONAL);
        active.setOwnerUuid(owner);
        active.setRevoked(false);
        assertThrows(
                ConflictException.class,
                () -> new ApiKeyServiceImpl(mapperReturning(active, 0), config, businessApi, treasuryApi, flags)
                        .reissueKey(6, owner));
    }

    // ---- Service-side authorization boundary (plugin-architecture/0005) ----
    // These pin that reissue/revoke enforce ownership (PERSONAL) / proprietorship
    // (BUSINESS) in the SERVICE, regardless of caller — so removing the check makes
    // them fail even though the command handler still pre-checks.

    @Test
    void reissueKey_personal_nonOwner_isRejectedByService_neverWritesReissue() {
        UUID owner = UUID.randomUUID();
        UUID intruder = UUID.randomUUID();
        ApiKey active = personalKey(1, owner);
        ApiKeyMapper mapper = trackingMapper(active);

        assertThrows(
                NoPermissionException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).reissueKey(1, intruder));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void revokeKey_personal_nonOwner_isRejectedByService_neverRevokes() {
        UUID owner = UUID.randomUUID();
        UUID intruder = UUID.randomUUID();
        ApiKeyMapper mapper = trackingMapper(personalKey(1, owner));

        assertThrows(
                NoPermissionException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).revokeKey(1, intruder));
        verify(mapper, never()).revoke(anyInt());
    }

    private ApiKey governmentKey(int keyId, int accountId, UUID owner) {
        ApiKey k = personalKey(keyId, owner);
        k.setKeyType(KeyType.GOVERNMENT);
        k.setAccountId(accountId);
        return k;
    }

    /**
     * The given players are authorizers of the account. Only the group-aware check answers
     * true; the direct-rows list stays empty, so a test passes only when the service asks
     * the group-aware question (an authorizer reached through a LuckPerms group has no row).
     */
    private void stubAuthorizers(int accountId, UUID... uuids) {
        for (UUID u : uuids) when(treasuryApi.isAccountAuthorizer(u, accountId)).thenReturn(true);
    }

    @Test
    void revokeKey_government_authorizerThroughAGroupWhoDidNotIssueIt_revokes() {
        UUID issuer = UUID.randomUUID();
        UUID authorizer = UUID.randomUUID();
        stubAuthorizers(42, authorizer);
        ApiKeyMapper mapper = trackingMapper(governmentKey(5, 42, issuer));

        service(mapper).revokeKey(5, authorizer);

        verify(mapper).revoke(5);
    }

    @Test
    void revokeKey_government_nonAuthorizer_isRejected_neverRevokes() {
        UUID issuer = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        stubAuthorizers(42, UUID.randomUUID());
        ApiKeyMapper mapper = trackingMapper(governmentKey(5, 42, issuer));

        assertThrows(NoPermissionException.class, () -> service(mapper).revokeKey(5, other));
        verify(mapper, never()).revoke(anyInt());
    }

    @Test
    void revokeKey_government_owner_revokes() {
        UUID issuer = UUID.randomUUID();
        ApiKeyMapper mapper = trackingMapper(governmentKey(5, 42, issuer));

        service(mapper).revokeKey(5, issuer);

        verify(mapper).revoke(5);
    }

    @Test
    void reissueKey_government_authorizerWhoIsNotTheOwner_isRejected_neverWritesReissue() {
        UUID issuer = UUID.randomUUID();
        UUID authorizer = UUID.randomUUID();
        stubAuthorizers(42, authorizer);
        ApiKeyMapper mapper = trackingMapper(governmentKey(5, 42, issuer));

        assertThrows(NoPermissionException.class, () -> service(mapper).reissueKey(5, authorizer));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void listGovernmentKeys_includesOwnedKeysAndKeysOfAccountsTheCallerAuthorizesThroughAGroup() {
        UUID player = UUID.randomUUID();
        UUID issuer = UUID.randomUUID();
        ApiKey owned = governmentKey(3, 41, player);
        ApiKey ofAuthorizedAccount = governmentKey(5, 42, issuer);
        ApiKey ofMemberOnlyAccount = governmentKey(6, 43, issuer);
        var mapper = mock(ApiKeyMapper.class);
        when(mapper.findByOwnerAndType(player, KeyType.GOVERNMENT)).thenReturn(List.of(owned));
        when(mapper.findGovernmentByAccount(42)).thenReturn(List.of(ofAuthorizedAccount));
        when(mapper.findGovernmentByAccount(43)).thenReturn(List.of(ofMemberOnlyAccount));
        when(treasuryApi.getAccountsByMember(player))
                .thenReturn(List.of(
                        govAccount(42),
                        govAccount(43),
                        io.paradaux.treasury.model.economy.Account.builder()
                                .accountId(44)
                                .accountType(io.paradaux.treasury.model.economy.AccountType.PERSONAL)
                                .build()));
        stubAuthorizers(42, player);
        stubAuthorizers(43, UUID.randomUUID());

        assertEquals(
                List.of(3, 5),
                service(mapper).listGovernmentKeys(player).stream()
                        .map(ApiKey::getKeyId)
                        .toList());
    }

    private static io.paradaux.treasury.model.economy.Account govAccount(int id) {
        return io.paradaux.treasury.model.economy.Account.builder()
                .accountId(id)
                .accountType(io.paradaux.treasury.model.economy.AccountType.GOVERNMENT)
                .build();
    }

    @Test
    void revokeKey_personal_owner_revokes() {
        UUID owner = UUID.randomUUID();
        ApiKeyMapper mapper = trackingMapper(personalKey(1, owner));

        new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).revokeKey(1, owner);
        verify(mapper).revoke(1);
    }

    @Test
    void reissueKey_business_nonProprietor_isRejectedByService_neverWritesReissue() {
        UUID actor = UUID.randomUUID();
        ApiKey biz = businessKey(1, 7);
        FirmApi firms = mock(FirmApi.class);
        when(businessApi.firms()).thenReturn(firms);
        when(firms.isProprietor(7, actor)).thenReturn(false);
        ApiKeyMapper mapper = trackingMapper(biz);

        assertThrows(
                NoPermissionException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).reissueKey(1, actor));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void revokeKey_business_currentProprietor_revokes() {
        UUID actor = UUID.randomUUID();
        FirmApi firms = mock(FirmApi.class);
        when(businessApi.firms()).thenReturn(firms);
        when(firms.isProprietor(7, actor)).thenReturn(true);
        ApiKeyMapper mapper = trackingMapper(businessKey(1, 7));

        new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).revokeKey(1, actor);
        verify(mapper).revoke(1);
    }

    @Test
    void reissueKey_business_byNewProprietor_carriesActingProprietorIdentity_inTokenAndRow() {
        // The key was issued by a proprietor who has since handed the firm over. The
        // REST API attributes everything done with the token to its subject, so a
        // reissue by the current proprietor must not keep minting the old identity.
        UUID formerProprietor = UUID.randomUUID();
        UUID currentProprietor = UUID.randomUUID();
        ApiKey biz = businessKey(1, 7);
        biz.setOwnerUuid(formerProprietor);
        FirmApi firms = mock(FirmApi.class);
        when(businessApi.firms()).thenReturn(firms);
        when(firms.isProprietor(7, currentProprietor)).thenReturn(true);
        when(firms.getFirmById(7))
                .thenReturn(new io.paradaux.business.model.Firm(7, null, null, null, null, null, false, null, null));
        ApiKeyMapper mapper = trackingMapper(biz);

        ApiKey reissued =
                new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).reissueKey(1, currentProprietor);

        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(SECRET))
                .build()
                .parseSignedClaims(reissued.getToken())
                .getPayload();
        assertEquals(
                currentProprietor.toString(),
                claims.getSubject(),
                "token subject must be the proprietor who reissued, not the original issuer");
        assertEquals(7, claims.get("firm", Integer.class));
        assertEquals(currentProprietor, reissued.getOwnerUuid());
        // ...and the persisted row is moved to the same identity as the token.
        verify(mapper)
                .reissue(
                        org.mockito.ArgumentMatchers.eq(1),
                        org.mockito.ArgumentMatchers.eq(currentProprietor),
                        org.mockito.ArgumentMatchers.eq(reissued.getJwtId()),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void reissueKey_personal_keepsOwnerIdentity() {
        UUID owner = UUID.randomUUID();
        ApiKey personal = personalKey(1, owner);
        personal.setAccountId(4);
        ApiKeyMapper mapper = trackingMapper(personal);

        ApiKey reissued = new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).reissueKey(1, owner);

        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(SECRET))
                .build()
                .parseSignedClaims(reissued.getToken())
                .getPayload();
        assertEquals(owner.toString(), claims.getSubject());
        assertEquals(owner, reissued.getOwnerUuid());
        verify(mapper)
                .reissue(
                        org.mockito.ArgumentMatchers.eq(1),
                        org.mockito.ArgumentMatchers.eq(owner),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    // ---- SERVICE keys are backend credentials: never player-manageable ----

    @Test
    void reissueKey_service_isRejectedEvenForItsOwner_neverWritesReissue() {
        UUID owner = UUID.randomUUID();
        ApiKeyMapper mapper = trackingMapper(serviceKey(1, owner));

        assertThrows(
                NoPermissionException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).reissueKey(1, owner));
        verify(mapper, never())
                .reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void revokeKey_service_isRejectedEvenForItsOwner_neverRevokes() {
        UUID owner = UUID.randomUUID();
        ApiKeyMapper mapper = trackingMapper(serviceKey(1, owner));

        assertThrows(
                NoPermissionException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags).revokeKey(1, owner));
        verify(mapper, never()).revoke(anyInt());
    }

    @Test
    void reissueKey_missingKey_throwsNotFound() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        when(mapper.findById(9)).thenReturn(null);
        assertThrows(
                NotFoundException.class,
                () -> new ApiKeyServiceImpl(mapper, config, businessApi, treasuryApi, flags)
                        .reissueKey(9, UUID.randomUUID()));
    }

    private static ApiKey personalKey(int keyId, UUID owner) {
        ApiKey k = new ApiKey();
        k.setKeyId(keyId);
        k.setKeyType(KeyType.PERSONAL);
        k.setOwnerUuid(owner);
        k.setRevoked(false);
        return k;
    }

    private static ApiKey serviceKey(int keyId, UUID owner) {
        ApiKey k = new ApiKey();
        k.setKeyId(keyId);
        k.setKeyType(KeyType.SERVICE);
        k.setOwnerUuid(owner);
        k.setRevoked(false);
        return k;
    }

    private static ApiKey businessKey(int keyId, int firmId) {
        ApiKey k = new ApiKey();
        k.setKeyId(keyId);
        k.setKeyType(KeyType.BUSINESS);
        k.setFirmId(firmId);
        k.setRevoked(false);
        return k;
    }

    /** A Mockito mapper whose findById returns {@code found}, so `never()` verifications work. */
    private static ApiKeyMapper trackingMapper(ApiKey found) {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        when(mapper.findById(found.getKeyId())).thenReturn(found);
        when(mapper.reissue(
                        anyInt(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(1);
        return mapper;
    }

    /** In-memory mapper whose findById returns {@code found} and reissue affects {@code rows}. */
    private static ApiKeyMapper mapperReturning(ApiKey found, int rows) {
        return new ApiKeyMapper() {
            @Override
            public void insert(ApiKey k) {}

            @Override
            public ApiKey findById(int keyId) {
                return found;
            }

            @Override
            public int reissue(int keyId, UUID ownerUuid, String jwtId, Instant issuedAt, Instant expiresAt) {
                return rows;
            }

            @Override
            public int revoke(int keyId) {
                return 1;
            }

            @Override
            public List<ApiKey> findByOwnerAndType(UUID ownerUuid, KeyType keyType) {
                return List.of();
            }

            @Override
            public List<ApiKey> findBusinessAccessibleByEmployee(UUID playerUuid) {
                return List.of();
            }

            @Override
            public List<ApiKey> findGovernmentByAccount(int accountId) {
                return List.of();
            }

            @Override
            public List<ApiKey> findBusinessForProprietor(UUID playerUuid) {
                return List.of();
            }
        };
    }

    @Test
    void mintWithBase64Secret_verifiesUnderTheSharedDerivation() {
        // The production-recommended secret format is base64:<random>; exercise it
        // through the real JwtKeys derivation (ADT test-bypasses-jwtkeys-derivation)
        // so a regression in the base64 path can't pass while breaking minted tokens.
        String base64Secret = "base64:"
                + Base64.getEncoder()
                        .encodeToString(
                                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)); // 32 bytes
        ApiConfiguration base64Config = new ApiConfiguration() {
            @Override
            public String getJwtSecret() {
                return base64Secret;
            }
        };
        ApiKey key = new ApiKeyServiceImpl(mapper(11), base64Config, businessApi, treasuryApi, flags)
                .issuePersonalKey(4, UUID.randomUUID());
        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(base64Secret))
                .build()
                .parseSignedClaims(key.getToken())
                .getPayload();
        assertEquals("PERSONAL", claims.get("type", String.class));
        assertEquals(4, claims.get("acc", Integer.class));
    }

    /** The real production derivation — both mint (here) and the REST verifier use io.paradaux.common.JwtKeys. */
    private static SecretKey deriveKey(String secret) {
        return JwtKeys.deriveHmacKey(secret);
    }

    // ---- Read pass-through coverage (ADT treasury-api-plugin/testing/0007) ----
    // These service methods carry no logic beyond routing to the correct mapper
    // query; the risk is a mis-wire (e.g. listKeys hitting the business-accessible
    // query, or the wrong type). Each test pins the exact mapper call so a
    // regression that swaps the delegation target fails here.

    @Test
    void getKey_returnsMapperRowById() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        ApiKey found = new ApiKey();
        found.setKeyId(88);
        when(mapper.findById(88)).thenReturn(found);

        ApiKey result = service(mapper).getKey(88);

        assertSame(found, result, "getKey must return the mapper's findById row unchanged");
        verify(mapper).findById(88);
    }

    @Test
    void getKey_missing_returnsNull() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        when(mapper.findById(99)).thenReturn(null);
        assertNull(service(mapper).getKey(99));
    }

    @Test
    void listKeys_queriesByOwnerAndType_notTheEmployeeAccessQuery() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        UUID owner = UUID.randomUUID();
        ApiKey a = new ApiKey();
        when(mapper.findByOwnerAndType(owner, KeyType.PERSONAL)).thenReturn(List.of(a));

        List<ApiKey> result = service(mapper).listKeys(owner, KeyType.PERSONAL);

        assertEquals(List.of(a), result);
        // Must route to the owner/type query with the caller's exact type —
        // never the employee-access query.
        verify(mapper).findByOwnerAndType(owner, KeyType.PERSONAL);
        verifyNoMoreInteractions(mapper);
    }

    // ---- the persisted key row must describe the minted token exactly ----
    // The REST API checks a presented token against its api_keys row (type, scope,
    // owner, jti, expiry). A row that drifts from the token either rejects a valid
    // key or — worse — never expires / grants the wrong scope.

    @Test
    void issuePersonalKey_persistsARowMatchingTheToken_expiringIn180Days() {
        UUID owner = UUID.randomUUID();
        ApiKey[] inserted = new ApiKey[1];
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        org.mockito.Mockito.doAnswer(inv -> {
                    ApiKey k = inv.getArgument(0);
                    k.setKeyId(42);
                    inserted[0] = copyOf(k);
                    return null;
                })
                .when(mapper)
                .insert(org.mockito.ArgumentMatchers.any());

        ApiKey key = service(mapper).issuePersonalKey(7, owner);
        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(SECRET))
                .build()
                .parseSignedClaims(key.getToken())
                .getPayload();

        ApiKey row = inserted[0];
        assertEquals(KeyType.PERSONAL, row.getKeyType());
        assertEquals(7, row.getAccountId());
        assertNull(row.getFirmId());
        assertEquals(owner, row.getOwnerUuid());
        assertEquals(claims.getId(), row.getJwtId());
        assertNull(row.getToken(), "the token is never persisted (ADT-6)");
        assertEquals(
                claims.getIssuedAt().toInstant(), row.getIssuedAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        assertEquals(
                claims.getExpiration().toInstant(),
                row.getExpiresAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        assertEquals(java.time.Duration.ofDays(180), java.time.Duration.between(row.getIssuedAt(), row.getExpiresAt()));
    }

    @Test
    void issueBusinessKey_persistsTheFirmScope_notAnAccount() {
        ApiKey[] inserted = new ApiKey[1];
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        org.mockito.Mockito.doAnswer(inv -> {
                    inserted[0] = copyOf(inv.getArgument(0));
                    return null;
                })
                .when(mapper)
                .insert(org.mockito.ArgumentMatchers.any());
        UUID proprietor = UUID.randomUUID();
        stubFirm(3, proprietor, false);

        service(mapper).issueBusinessKey(3, proprietor);

        assertEquals(KeyType.BUSINESS, inserted[0].getKeyType());
        assertEquals(3, inserted[0].getFirmId());
        assertNull(inserted[0].getAccountId());
    }

    @Test
    void reissueKey_movesIssuedAndExpiryForward_inTokenRowAndResult() {
        UUID owner = UUID.randomUUID();
        ApiKey personal = personalKey(1, owner);
        Instant oldIssued = Instant.parse("2020-01-01T00:00:00Z");
        personal.setIssuedAt(oldIssued);
        personal.setExpiresAt(oldIssued.plus(java.time.Duration.ofDays(180)));
        ApiKeyMapper mapper = trackingMapper(personal);

        ApiKey reissued = service(mapper).reissueKey(1, owner);

        org.mockito.ArgumentCaptor<Instant> issued = org.mockito.ArgumentCaptor.forClass(Instant.class);
        org.mockito.ArgumentCaptor<Instant> expires = org.mockito.ArgumentCaptor.forClass(Instant.class);
        verify(mapper)
                .reissue(
                        org.mockito.ArgumentMatchers.eq(1),
                        org.mockito.ArgumentMatchers.eq(owner),
                        org.mockito.ArgumentMatchers.eq(reissued.getJwtId()),
                        issued.capture(),
                        expires.capture());
        assertEquals(issued.getValue(), reissued.getIssuedAt());
        assertEquals(expires.getValue(), reissued.getExpiresAt());
        assertEquals(java.time.Duration.ofDays(180), java.time.Duration.between(issued.getValue(), expires.getValue()));
        assertTrue(issued.getValue().isAfter(oldIssued));
        Claims claims = Jwts.parser()
                .verifyWith(deriveKey(SECRET))
                .build()
                .parseSignedClaims(reissued.getToken())
                .getPayload();
        assertEquals(
                expires.getValue().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                claims.getExpiration().toInstant());
    }

    @Test
    void revokeKey_unknownKey_isNotFound_andRevokesNothing() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        when(mapper.findById(5)).thenReturn(null);
        assertThrows(NotFoundException.class, () -> service(mapper).revokeKey(5, UUID.randomUUID()));
        verify(mapper, never()).revoke(anyInt());
    }

    private static ApiKey copyOf(ApiKey k) {
        ApiKey c = new ApiKey();
        c.setKeyId(k.getKeyId());
        c.setKeyType(k.getKeyType());
        c.setAccountId(k.getAccountId());
        c.setFirmId(k.getFirmId());
        c.setOwnerUuid(k.getOwnerUuid());
        c.setJwtId(k.getJwtId());
        c.setToken(k.getToken());
        c.setIssuedAt(k.getIssuedAt());
        c.setExpiresAt(k.getExpiresAt());
        return c;
    }

    @Test
    void listBusinessKeysAccessibleByEmployee_queriesTheEmployeeAccessJoin() {
        ApiKeyMapper mapper = mock(ApiKeyMapper.class);
        UUID employee = UUID.randomUUID();
        ApiKey a = new ApiKey();
        when(mapper.findBusinessAccessibleByEmployee(employee)).thenReturn(List.of(a));

        List<ApiKey> result = service(mapper).listBusinessKeysAccessibleByEmployee(employee);

        assertEquals(List.of(a), result);
        verify(mapper).findBusinessAccessibleByEmployee(employee);
        verifyNoMoreInteractions(mapper);
    }
}
