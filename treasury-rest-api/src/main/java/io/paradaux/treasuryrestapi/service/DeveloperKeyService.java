package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.DeveloperKeyRequest;
import io.paradaux.treasuryrestapi.dto.DeveloperKeyResponse;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.mapper.ApiKeyMapper;
import io.paradaux.treasuryrestapi.mapper.DeveloperKeyMapper;
import io.paradaux.treasuryrestapi.mapper.FirmMapper;
import io.paradaux.treasuryrestapi.model.ApiKey;
import io.paradaux.treasuryrestapi.model.Firm;
import io.paradaux.treasuryrestapi.model.NewApiKey;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.KeyType;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A player managing their own API keys through the Explorer (PAR-668). The rules are those of
 * {@code ApiKeyServiceImpl} in treasury-api-plugin, for PERSONAL and BUSINESS keys only. Locks
 * are taken firm first, then key, the order a proprietor change uses.
 */
@Service
public class DeveloperKeyService {

    private static final Logger log = LoggerFactory.getLogger(DeveloperKeyService.class);
    private static final int MAX_LABEL = 64;

    private final DeveloperKeyMapper keys;
    private final ApiKeyMapper apiKeys;
    private final FirmMapper firms;
    private final AccountMapper accounts;
    private final AuthService auth;
    private final DeveloperAppGate gate;

    public DeveloperKeyService(
            DeveloperKeyMapper keys,
            ApiKeyMapper apiKeys,
            FirmMapper firms,
            AccountMapper accounts,
            AuthService auth,
            DeveloperAppGate gate) {
        this.keys = keys;
        this.apiKeys = apiKeys;
        this.firms = firms;
        this.accounts = accounts;
        this.auth = auth;
        this.gate = gate;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DeveloperKeyResponse issue(VerifiedToken token, UUID player, DeveloperKeyRequest request) {
        require(token, player);
        KeyType type = issuableType(request.type());
        String label = label(request.label());

        Long accountId = request.accountId();
        Long firmId = null;
        if (type == KeyType.PERSONAL) {
            if (request.firmId() != null) throw invalid("A personal key has no firm.");
            if (accountId == null) accountId = accounts.findPersonalAccountIdByOwner(player);
            if (accountId == null || !keys.ownsPersonalAccount(accountId, player)) {
                throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Personal account not found.");
            }
        } else {
            firmId = request.firmId();
            if (firmId == null) throw invalid("Field 'firmId' is required for a business key.");
            Firm firm = requireProprietor(firmId, player);
            requireActive(firm);
            if (accountId != null) requireFirmAccount(firmId, accountId);
        }

        UUID jti = UUID.randomUUID();
        Instant now = Instant.now();
        Instant expiresAt = now.plus(AuthService.TOKEN_LIFETIME_DAYS, ChronoUnit.DAYS);
        NewApiKey row = NewApiKey.builder()
                .keyType(type.name())
                .accountId(accountId)
                .firmId(firmId)
                .owner(player)
                .jwtId(jti.toString())
                .issuedAt(utc(now))
                .expiresAt(utc(expiresAt))
                .build();
        keys.insert(row);
        if (label != null) keys.setLabel(row.getKeyId(), label);
        String signed = auth.signKey(row.getKeyId(), player, type, accountId, firmId, jti, now, expiresAt);
        log.info("Player issued api keyId={} type={}", row.getKeyId(), type);
        return new DeveloperKeyResponse(row.getKeyId(), signed, expiresAt);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DeveloperKeyResponse reissue(VerifiedToken token, UUID player, long keyId) {
        require(token, player);
        ApiKey key = lockManageable(player, keyId);
        if (key.isRevoked()) throw revoked();
        KeyType type = KeyType.parse(key.getKeyType());
        Long accountId = widen(key.getAccountId());
        Long firmId = widen(key.getFirmId());
        if (type == KeyType.BUSINESS) {
            if (accountId != null) requireFirmAccount(firmId, accountId);
            else requireActive(firms.findFirmById(firmId));
        }

        UUID jti = UUID.randomUUID();
        Instant now = Instant.now();
        Instant expiresAt = now.plus(AuthService.TOKEN_LIFETIME_DAYS, ChronoUnit.DAYS);
        // The key belongs to whoever reissued it: a business key moves to the acting proprietor.
        if (keys.reissue(keyId, player, jti.toString(), utc(now), utc(expiresAt)) != 1) throw revoked();
        String signed = auth.signKey(keyId, player, type, accountId, firmId, jti, now, expiresAt);
        log.info("Player reissued api keyId={}", keyId);
        return new DeveloperKeyResponse(keyId, signed, expiresAt);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(VerifiedToken token, UUID player, long keyId) {
        require(token, player);
        lockManageable(player, keyId);
        apiKeys.revoke(keyId);
        apiKeys.deactivateWebhooks(keyId);
        log.info("Player revoked api keyId={}", keyId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void relabel(VerifiedToken token, UUID player, long keyId, String label) {
        require(token, player);
        String checked = label(label);
        lockManageable(player, keyId);
        keys.setLabel(keyId, checked);
    }

    private void require(VerifiedToken token, UUID player) {
        AdminScope.require(token);
        if (player == null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "A linked player is required.");
        }
        gate.require(player);
        if (!keys.hasLinkedIdentity(player)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "A linked player is required.");
        }
    }

    /**
     * Locks the key after checking that {@code player} may manage it: a personal key only as
     * its owner, a business key only as the firm's current proprietor.
     */
    private ApiKey lockManageable(UUID player, long keyId) {
        // The type and firm of a key never change, so this read can decide which firm to lock.
        ApiKey seen = keys.find(keyId);
        if (seen == null) throw keyNotFound();
        if (KeyType.BUSINESS.matches(seen.getKeyType())) {
            if (seen.getFirmId() == null) throw noAccess();
            requireProprietor(seen.getFirmId(), player);
        }
        ApiKey locked = keys.lock(keyId);
        if (locked == null) throw keyNotFound();
        if (KeyType.PERSONAL.matches(locked.getKeyType())) {
            if (!player.equals(locked.getOwnerUuid())) throw noAccess();
        } else if (!KeyType.BUSINESS.matches(locked.getKeyType())) {
            throw noAccess();
        }
        return locked;
    }

    private Firm requireProprietor(long firmId, UUID player) {
        Firm firm = firms.lockFirmById(firmId);
        if (firm == null || !player.equals(firm.getProprietorUuid())) throw noAccess();
        return firm;
    }

    private static void requireActive(Firm firm) {
        if (firm == null || firm.isArchived()) {
            throw new ApiException(HttpStatus.CONFLICT, "FIRM_ARCHIVED", "This firm is disbanded.");
        }
    }

    private void requireFirmAccount(long firmId, long accountId) {
        Firm firm = firms.findFirmById(firmId);
        requireActive(firm);
        if (firms.isFirmAccount(firmId, accountId) == 0) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Firm account not found.");
        }
    }

    private static KeyType issuableType(String raw) {
        if (KeyType.PERSONAL.matches(raw)) return KeyType.PERSONAL;
        if (KeyType.BUSINESS.matches(raw)) return KeyType.BUSINESS;
        throw invalid("Field 'type' must be PERSONAL or BUSINESS.");
    }

    private static String label(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String label = raw.strip();
        if (label.length() > MAX_LABEL || label.chars().anyMatch(Character::isISOControl)) {
            throw invalid("Field 'label' must be at most 64 characters on one line.");
        }
        AppRules.requirePrintable(label, "label", false);
        return label;
    }

    private static Long widen(Integer value) {
        return value == null ? null : value.longValue();
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BODY", message);
    }

    private static ApiException keyNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "KEY_NOT_FOUND", "API key not found.");
    }

    private static ApiException noAccess() {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You cannot manage this key.");
    }

    private static ApiException revoked() {
        return new ApiException(HttpStatus.CONFLICT, "TOKEN_REVOKED", "Key is revoked; issue a new key.");
    }
}
