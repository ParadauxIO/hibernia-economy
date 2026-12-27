package io.paradaux.treasuryapi.services;

import io.paradaux.treasuryapi.model.economy.ApiKey;
import io.paradaux.treasuryapi.model.economy.KeyType;
import java.util.List;
import java.util.UUID;

public interface ApiKeyService {
    /**
     * Issues a key for one active government account the issuer can spend from.
     * The caller must enforce {@code treasuryapi.government.issue}.
     */
    ApiKey issueGovernmentKey(int accountId, UUID ownerUuid);

    ApiKey issuePersonalKey(int accountId, UUID ownerUuid);

    ApiKey issueBusinessKey(int firmId, UUID ownerUuid);

    /** Issues a key restricted to one currently linked account of the firm. */
    ApiKey issueBusinessKey(int firmId, int accountId, UUID ownerUuid);

    /**
     * Reissues (rotates) the key on behalf of {@code actingUuid}. The service is the
     * authoritative authorization boundary (treasury-api-plugin/plugin-architecture/0005):
     * it enforces that the acting player may manage the key — the current owner of a
     * PERSONAL/GOVERNMENT key, or a current proprietor of a BUSINESS key's firm — regardless of
     * caller. Government keys also require current spend access to the account.
     * Throws {@code NotFoundException} if no such key exists,
     * {@code NoPermissionException} if the acting player may not manage it, and
     * {@code ConflictException} if the key is revoked (revocation is terminal).
     */
    ApiKey reissueKey(int keyId, UUID actingUuid);

    /**
     * Revokes the key on behalf of {@code actingUuid}. Requires the same ownership as
     * {@link #reissueKey(int, UUID)} even if spend access has been lost.
     * Throws {@code NotFoundException} if absent and
     * {@code NoPermissionException} if the acting player may not manage the key.
     */
    void revokeKey(int keyId, UUID actingUuid);

    /** Looks up a single key by id, or {@code null} if none exists. */
    ApiKey getKey(int keyId);

    /** Lists the keys of the given type owned by the player, ordered by key id. */
    List<ApiKey> listKeys(UUID ownerUuid, KeyType keyType);

    /**
     * Lists the GOVERNMENT keys the player owns, plus every GOVERNMENT key of each government
     * account the player is currently an authorizer of (directly or through a group), whoever
     * issued it (ADT-269).
     */
    List<ApiKey> listGovernmentKeys(UUID playerUuid);

    /**
     * Lists the BUSINESS keys the player issued, plus every active BUSINESS key of each
     * firm they are currently the proprietor of, whoever issued it (ADT-234).
     */
    List<ApiKey> listBusinessKeysForProprietor(UUID proprietorUuid);

    /** Lists BUSINESS keys for every firm the player is currently employed at. */
    List<ApiKey> listBusinessKeysAccessibleByEmployee(UUID employeeUuid);
}
