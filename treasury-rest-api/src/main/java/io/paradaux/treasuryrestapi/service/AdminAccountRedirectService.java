package io.paradaux.treasuryrestapi.service;

import io.paradaux.treasuryrestapi.dto.AccountRedirectChangeResponse;
import io.paradaux.treasuryrestapi.dto.RetirePlayerNameResponse;
import io.paradaux.treasuryrestapi.exception.ApiException;
import io.paradaux.treasuryrestapi.mapper.AccountMapper;
import io.paradaux.treasuryrestapi.mapper.AccountRedirectMapper;
import io.paradaux.treasuryrestapi.mapper.PlayerNameMapper;
import io.paradaux.treasuryrestapi.model.Account;
import io.paradaux.treasuryrestapi.model.AccountRedirect;
import io.paradaux.treasuryrestapi.security.AdminScope;
import io.paradaux.treasuryrestapi.security.VerifiedToken;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SERVICE-scoped admin management of {@code account_redirects}: which government
 * account a player's Vault calls use instead of their personal wallet. Consumed by the
 * economy-explorer account-redirect tool, so the table has one runtime writer with one
 * place for validation.
 *
 * <p>A redirect lets whoever controls that Minecraft account spend from the government
 * account through any Vault plugin, so every write names the redirect the caller last
 * saw and is refused if the stored one differs.
 *
 * <p>It also retires the name of a player whose redirect is in place, so a government
 * account can be the only holder of the name it shares with a legacy Minecraft account.
 */
@Service
public class AdminAccountRedirectService {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountRedirectService.class);
    private static final int MAX_NOTE_LENGTH = 255; // account_redirects.note VARCHAR(255)
    private static final UUID NIL = new UUID(0L, 0L);

    private final AccountRedirectMapper redirects;
    private final AccountMapper accounts;
    private final PlayerNameMapper playerNames;

    public AdminAccountRedirectService(
            AccountRedirectMapper redirects, AccountMapper accounts, PlayerNameMapper playerNames) {
        this.redirects = redirects;
        this.accounts = accounts;
        this.playerNames = playerNames;
    }

    /**
     * Creates the redirect ({@code expectedAccountId} null) or changes its target and
     * note ({@code expectedAccountId} = the target the caller last saw).
     */
    @Transactional
    public AccountRedirectChangeResponse save(
            VerifiedToken verified, UUID playerUuid, long accountId, String note, Long expectedAccountId) {
        AdminScope.require(verified);
        requirePlayerUuid(playerUuid);
        String storedNote = normaliseNote(note);

        if (expectedAccountId == null) {
            // A plain read: locking a missing row takes a gap lock that deadlocks two concurrent creates.
            AccountRedirect existing = redirects.find(playerUuid);
            if (existing != null) throw alreadyExists(existing);
            requireActiveGovernmentAccount(accountId);
            try {
                redirects.insert(playerUuid, accountId, storedNote);
            } catch (DuplicateKeyException concurrentCreate) {
                throw new ApiException(
                        HttpStatus.CONFLICT,
                        "REDIRECT_EXISTS",
                        "That player already has a redirect. Refresh to see it.");
            }
            log.info(
                    "Admin created account redirect player={} accountId={} by keyId={}",
                    playerUuid,
                    accountId,
                    verified.keyId());
            return new AccountRedirectChangeResponse(null, new AccountRedirect(playerUuid, accountId, storedNote));
        }

        AccountRedirect previous = requireUnchanged(playerUuid, expectedAccountId);
        // Keeping the target only edits the note, which must stay possible after that account is archived.
        if (previous.getAccountId() != accountId) requireActiveGovernmentAccount(accountId);
        redirects.update(playerUuid, accountId, storedNote);
        log.info(
                "Admin changed account redirect player={} accountId={} (was {}) by keyId={}",
                playerUuid,
                accountId,
                previous.getAccountId(),
                verified.keyId());
        return new AccountRedirectChangeResponse(previous, new AccountRedirect(playerUuid, accountId, storedNote));
    }

    /** Removes the redirect, provided it still points at {@code expectedAccountId}. */
    @Transactional
    public AccountRedirectChangeResponse remove(VerifiedToken verified, UUID playerUuid, Long expectedAccountId) {
        AdminScope.require(verified);
        requirePlayerUuid(playerUuid);
        if (expectedAccountId == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_PARAM", "Query parameter 'expectedAccountId' is required.");
        }
        AccountRedirect previous = requireUnchanged(playerUuid, expectedAccountId);
        redirects.delete(playerUuid);
        log.info(
                "Admin removed account redirect player={} accountId={} by keyId={}",
                playerUuid,
                previous.getAccountId(),
                verified.keyId());
        return new AccountRedirectChangeResponse(previous, null);
    }

    /**
     * Takes the player's name away (the player row, wallet and history are kept) so only
     * the government account holds it. Refused unless the redirect still points at
     * {@code expectedAccountId}, the player still holds {@code expectedName}, and that
     * is the government account's name.
     */
    @Transactional
    public RetirePlayerNameResponse retirePlayerName(
            VerifiedToken verified, UUID playerUuid, long expectedAccountId, String expectedName) {
        AdminScope.require(verified);
        requirePlayerUuid(playerUuid);
        // The player's row is locked before the redirect. Treasury locks a player's row when they
        // log in and, while the name namespace is enforced, then reads their redirect. Taking the
        // two in the same order here means a login and a retire can never wait on each other.
        String current = playerNames.findNameForUpdate(playerUuid);
        requireUnchanged(playerUuid, expectedAccountId);

        if (current == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "PLAYER_NAME_CHANGED", "That player has no name on record. Refresh the page.");
        }
        if (!current.equals(expectedName)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "PLAYER_NAME_CHANGED",
                    "That player is now called " + current + ". Refresh the page.");
        }
        if (playerNames.retireIfSharedWithGovernment(playerUuid, expectedAccountId, expectedName) == 0) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "PLAYER_NAME_NOT_SHARED",
                    "Account #" + expectedAccountId + " is not a government account called " + expectedName
                            + ", so this player's name cannot be retired.");
        }
        log.info(
                "Admin retired player name player={} accountId={} by keyId={}",
                playerUuid,
                expectedAccountId,
                verified.keyId());
        return new RetirePlayerNameResponse(playerUuid, expectedAccountId, current);
    }

    // -------------------------------------------------------------------------

    /** Locks and returns the stored redirect, or refuses if it is gone or points elsewhere. */
    private AccountRedirect requireUnchanged(UUID playerUuid, long expectedAccountId) {
        AccountRedirect stored = redirects.findForUpdate(playerUuid);
        if (stored == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "REDIRECT_NOT_FOUND", "That redirect no longer exists.");
        }
        if (stored.getAccountId() != expectedAccountId) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "REDIRECT_CHANGED",
                    "This redirect now points at account #" + stored.getAccountId() + ". Refresh before changing it.");
        }
        return stored;
    }

    private static ApiException alreadyExists(AccountRedirect existing) {
        return new ApiException(
                HttpStatus.CONFLICT,
                "REDIRECT_EXISTS",
                "That player already has a redirect to account #" + existing.getAccountId() + ".");
    }

    private static void requirePlayerUuid(UUID playerUuid) {
        if (playerUuid == null || NIL.equals(playerUuid)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "INVALID_PARAM", "Path parameter 'playerUuid' must be a player UUID.");
        }
    }

    private void requireActiveGovernmentAccount(long accountId) {
        Account target = accounts.findById(accountId);
        if (target == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "Account not found.");
        }
        if (!"GOVERNMENT".equals(target.getAccountType())) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REDIRECT_TARGET",
                    "Account #" + accountId + " is a "
                            + target.getAccountType().toLowerCase(Locale.ROOT)
                            + " account. A redirect can only point at a government account.");
        }
        if (target.isArchived()) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REDIRECT_TARGET",
                    "Account #" + accountId + " is archived. A redirect can only point at an active account.");
        }
    }

    private static String normaliseNote(String note) {
        if (note == null || note.isBlank()) return null;
        String stripped = note.strip();
        if (stripped.length() > MAX_NOTE_LENGTH) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_BODY",
                    "Field 'note' must be at most " + MAX_NOTE_LENGTH + " characters.");
        }
        return stripped;
    }
}
