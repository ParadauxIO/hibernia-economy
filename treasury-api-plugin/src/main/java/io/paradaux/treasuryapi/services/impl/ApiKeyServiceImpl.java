package io.paradaux.treasuryapi.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.jsonwebtoken.Jwts;
import io.paradaux.business.api.BusinessApi;
import io.paradaux.common.JwtKeys;
import io.paradaux.hibernia.framework.exceptions.ConflictException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import io.paradaux.treasury.api.FeatureFlagApi;
import io.paradaux.treasury.api.TreasuryApi;
import io.paradaux.treasury.model.economy.AccountType;
import io.paradaux.treasuryapi.mappers.ApiKeyMapper;
import io.paradaux.treasuryapi.model.config.ApiConfiguration;
import io.paradaux.treasuryapi.model.economy.ApiKey;
import io.paradaux.treasuryapi.model.economy.KeyType;
import io.paradaux.treasuryapi.services.ApiKeyService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class ApiKeyServiceImpl implements ApiKeyService {

    private static final long KEY_LIFETIME_DAYS = 180;

    private final ApiKeyMapper apiKeyMapper;
    private final ApiConfiguration apiConfig;
    private volatile SecretKey signingKey;
    private final BusinessApi businessApi;
    private final TreasuryApi treasuryApi;
    private final FeatureFlagApi flags;

    @Inject
    public ApiKeyServiceImpl(
            ApiKeyMapper apiKeyMapper,
            ApiConfiguration apiConfig,
            BusinessApi businessApi,
            TreasuryApi treasuryApi,
            FeatureFlagApi flags) {
        this.apiKeyMapper = apiKeyMapper;
        this.apiConfig = apiConfig;
        this.businessApi = businessApi;
        this.treasuryApi = treasuryApi;
        this.flags = flags;
    }

    @Override
    @Transactional
    public ApiKey issuePersonalKey(int accountId, UUID ownerUuid) {
        return issue(KeyType.PERSONAL, accountId, null, ownerUuid);
    }

    @Override
    @Transactional
    public ApiKey issueBusinessKey(int firmId, UUID ownerUuid) {
        requireProprietorOfActiveFirm(firmId, ownerUuid);
        return issue(KeyType.BUSINESS, null, firmId, ownerUuid);
    }

    @Override
    @Transactional
    public ApiKey issueBusinessKey(int firmId, int accountId, UUID ownerUuid) {
        if (!businessApi.firms().isProprietor(firmId, ownerUuid)) {
            throw new NoPermissionException("treasuryapi.business.issue.no-access");
        }
        requireFirmAccount(firmId, accountId);
        return issue(KeyType.BUSINESS, accountId, firmId, ownerUuid);
    }

    @Override
    @Transactional
    public ApiKey issueGovernmentKey(int accountId, UUID ownerUuid) {
        requireGovernmentEnabled();
        requireGovernmentSpendAccess(accountId, ownerUuid);
        return issue(KeyType.GOVERNMENT, accountId, null, ownerUuid);
    }

    private void requireGovernmentEnabled() {
        if (!flags.isEnabled("treasury.government_api_keys")) {
            throw new ConflictException("treasuryapi.government.disabled");
        }
    }

    private void requireGovernmentSpendAccess(Integer accountId, UUID actor) {
        var account = accountId == null ? null : treasuryApi.getAccountById(accountId);
        if (account == null || account.getAccountType() != AccountType.GOVERNMENT || account.isArchived()) {
            throw new NoPermissionException("treasuryapi.government.issue.invalid-account");
        }
        if (!treasuryApi.canSpendFromAccount(actor, accountId)) {
            throw new NoPermissionException("treasuryapi.government.issue.no-access");
        }
    }

    /**
     * A firm-wide key is issued only by a current proprietor of a firm that has not
     * been disbanded (ADT-234). The command handler checks first for a clear message;
     * this is the authoritative check.
     */
    private void requireProprietorOfActiveFirm(int firmId, UUID actor) {
        if (!businessApi.firms().isProprietor(firmId, actor)) {
            throw new NoPermissionException("treasuryapi.business.issue.no-access");
        }
        requireActiveFirm(firmId);
    }

    private void requireActiveFirm(int firmId) {
        var firm = businessApi.firms().getFirmById(firmId);
        if (firm == null || Boolean.TRUE.equals(firm.getArchived())) {
            throw new NoPermissionException("treasuryapi.business.issue.firm-archived");
        }
    }

    private void requireFirmAccount(int firmId, int accountId) {
        var firm = businessApi.firms().getFirmByAccountId(accountId);
        if (firm == null || firm.getFirmId() != firmId || Boolean.TRUE.equals(firm.getArchived())) {
            throw new NoPermissionException("treasuryapi.business.issue.invalid-account");
        }
    }

    private ApiKey issue(KeyType keyType, Integer accountId, Integer firmId, UUID ownerUuid) {
        String jwtId = UUID.randomUUID().toString();
        Instant issuedAt = Instant.now();
        Instant expiresAt = issuedAt.plus(KEY_LIFETIME_DAYS, ChronoUnit.DAYS);

        ApiKey key = new ApiKey();
        key.setKeyType(keyType);
        key.setAccountId(accountId);
        key.setFirmId(firmId);
        key.setOwnerUuid(ownerUuid);
        key.setJwtId(jwtId);
        key.setIssuedAt(issuedAt);
        key.setExpiresAt(expiresAt);

        // Insert (no token column) to obtain the generated keyId.
        apiKeyMapper.insert(key);

        // Build the real JWT now that we have the keyId. It is set on the returned
        // object for one-time display to the issuer and is NEVER persisted (ADT-6).
        String token = buildJwt(key.getKeyId(), jwtId, keyType, accountId, firmId, ownerUuid, issuedAt, expiresAt);
        key.setToken(token);

        return key;
    }

    @Override
    @Transactional
    public ApiKey reissueKey(int keyId, UUID actingUuid) {
        ApiKey existing = apiKeyMapper.findById(keyId);
        if (existing == null) {
            throw new NotFoundException("treasuryapi.key.not-found");
        }
        // The service is the authorization boundary (plugin-architecture/0005): the
        // ownership/proprietorship check holds regardless of caller, so a handler that
        // forgot to pre-check (or a future non-command caller) still can't rotate a key
        // they don't control.
        requireCanManage(existing, actingUuid);
        // Revocation is terminal (ADT-110): a revoked key must not be resurrected
        // by reissuing it. Reject early so the caller gets a clear error and we
        // never mint a fresh token for a credential that was deliberately killed
        // (e.g. after a leak). Issue a new key instead.
        if (existing.isRevoked()) {
            throw new ConflictException("treasuryapi.key.revoked");
        }

        if (existing.getKeyType() == KeyType.BUSINESS) {
            if (existing.getAccountId() != null) {
                requireFirmAccount(existing.getFirmId(), existing.getAccountId());
            } else {
                requireActiveFirm(existing.getFirmId());
            }
        }

        if (existing.getKeyType() == KeyType.GOVERNMENT) {
            requireGovernmentEnabled();
            requireGovernmentSpendAccess(existing.getAccountId(), actingUuid);
        }

        String newJwtId = UUID.randomUUID().toString();
        Instant issuedAt = Instant.now();
        Instant expiresAt = issuedAt.plus(KEY_LIFETIME_DAYS, ChronoUnit.DAYS);
        // The reissued credential belongs to whoever rotated it. For PERSONAL keys
        // that is the unchanged owner (requireCanManage), but a BUSINESS key can be
        // rotated by a proprietor other than its original issuer (ADT-111) — and the
        // REST API attributes ledger initiators, rate limits, webhook ownership and
        // account-membership access to the JWT subject. Carrying the previous
        // proprietor's UUID forward would keep acting as them, so both the token and
        // the row move to the acting proprietor.
        String token = buildJwt(
                keyId,
                newJwtId,
                existing.getKeyType(),
                existing.getAccountId(),
                existing.getFirmId(),
                actingUuid,
                issuedAt,
                expiresAt);

        // The mapper's UPDATE is guarded by `AND revoked = 0`, so a key revoked
        // between the read above and this write affects 0 rows — treat that as a
        // terminal-state rejection rather than silently building an unusable token.
        int updated = apiKeyMapper.reissue(keyId, actingUuid, newJwtId, issuedAt, expiresAt);
        if (updated == 0) {
            throw new ConflictException("treasuryapi.key.revoked");
        }

        existing.setOwnerUuid(actingUuid);
        existing.setJwtId(newJwtId);
        existing.setToken(token); // one-time display only; not persisted (ADT-6)
        existing.setIssuedAt(issuedAt);
        existing.setExpiresAt(expiresAt);
        return existing;
    }

    @Override
    @Transactional
    public void revokeKey(int keyId, UUID actingUuid) {
        ApiKey existing = apiKeyMapper.findById(keyId);
        if (existing == null) {
            throw new NotFoundException("treasuryapi.key.not-found");
        }
        requireCanRevoke(existing, actingUuid);
        apiKeyMapper.revoke(keyId);
    }

    /**
     * Revocation is open to everyone who may manage the key and, for a GOVERNMENT key, to a
     * current authorizer of its account. Rotation stays with the key's owner, so it uses
     * {@link #requireCanManage} alone.
     */
    private void requireCanRevoke(ApiKey key, UUID actingUuid) {
        if (key.getKeyType() == KeyType.GOVERNMENT
                && !actingUuid.equals(key.getOwnerUuid())
                && isAuthorizer(key.getAccountId(), actingUuid)) {
            return;
        }
        requireCanManage(key, actingUuid);
    }

    /** Whether the player is a current authorizer of the account, directly or through a group. */
    private boolean isAuthorizer(Integer accountId, UUID playerUuid) {
        if (accountId == null || playerUuid == null) return false;
        return treasuryApi.isAccountAuthorizer(playerUuid, accountId);
    }

    /**
     * Enforces the per-key management invariant: a PERSONAL or GOVERNMENT key may be managed only by
     * its current owner; a BUSINESS key only by a CURRENT proprietor of its firm — never
     * the individual who happened to issue it (ADT-111), so the firm keeps control of its
     * own credential after a proprietor transfer. A SERVICE key is a backend credential
     * that no player may manage, whoever its owner column names. Throws
     * {@code NoPermissionException} on failure.
     */
    private void requireCanManage(ApiKey key, UUID actingUuid) {
        boolean allowed = switch (key.getKeyType()) {
            case BUSINESS -> key.getFirmId() != null && businessApi.firms().isProprietor(key.getFirmId(), actingUuid);
            case PERSONAL, GOVERNMENT ->
                key.getOwnerUuid() != null && key.getOwnerUuid().equals(actingUuid);
            case SERVICE -> false;
        };
        if (!allowed) {
            throw new NoPermissionException("treasuryapi.key.no-access");
        }
    }

    @Override
    public ApiKey getKey(int keyId) {
        return apiKeyMapper.findById(keyId);
    }

    @Override
    public List<ApiKey> listKeys(UUID ownerUuid, KeyType keyType) {
        return apiKeyMapper.findByOwnerAndType(ownerUuid, keyType);
    }

    @Override
    public List<ApiKey> listGovernmentKeys(UUID playerUuid) {
        Map<Integer, ApiKey> byId = new TreeMap<>();
        for (ApiKey key : apiKeyMapper.findByOwnerAndType(playerUuid, KeyType.GOVERNMENT)) {
            byId.put(key.getKeyId(), key);
        }
        // Start from the accounts that have government keys, not from the player's account
        // list: that list holds direct grants only, and an authorizer may hold the account
        // through a LuckPerms group.
        for (Integer accountId : apiKeyMapper.findAccountsWithGovernmentKeys()) {
            if (!isAuthorizer(accountId, playerUuid)) continue;
            for (ApiKey key : apiKeyMapper.findGovernmentByAccount(accountId)) {
                byId.putIfAbsent(key.getKeyId(), key);
            }
        }
        return new ArrayList<>(byId.values());
    }

    @Override
    public List<ApiKey> listBusinessKeysForProprietor(UUID proprietorUuid) {
        return apiKeyMapper.findBusinessForProprietor(proprietorUuid);
    }

    @Override
    public List<ApiKey> listBusinessKeysAccessibleByEmployee(UUID employeeUuid) {
        return apiKeyMapper.findBusinessAccessibleByEmployee(employeeUuid);
    }

    private String buildJwt(
            int keyId,
            String jwtId,
            KeyType keyType,
            Integer accountId,
            Integer firmId,
            UUID ownerUuid,
            Instant issuedAt,
            Instant expiresAt) {
        SecretKey key = signingKey();
        var builder = Jwts.builder()
                .header()
                .add("kid", String.valueOf(keyId))
                .and()
                .subject(ownerUuid.toString())
                .claim("type", keyType.name())
                .id(jwtId)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiresAt));

        if (accountId != null) builder.claim("acc", accountId);
        if (firmId != null) builder.claim("firm", firmId);

        return builder.signWith(key, Jwts.SIG.HS256).compact();
    }

    /** Derived once and reused: the derivation is deterministic and the legacy KDF logs a warning. */
    private SecretKey signingKey() {
        SecretKey key = signingKey;
        if (key == null) {
            key = JwtKeys.deriveHmacKey(apiConfig.jwtSecret());
            signingKey = key;
        }
        return key;
    }
}
