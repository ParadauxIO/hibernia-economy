package io.paradaux.business.services.impl;

import static io.paradaux.hibernia.framework.utils.StringUtils.random32;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.model.RolePermission;
import io.paradaux.business.services.FirmAccountService;
import io.paradaux.business.services.FirmRequestService;
import io.paradaux.business.services.FirmService;
import io.paradaux.business.services.FirmStaffService;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.exceptions.InternalException;
import io.paradaux.hibernia.framework.exceptions.NoPermissionException;
import io.paradaux.hibernia.framework.exceptions.NotFoundException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.apache.ibatis.exceptions.PersistenceException;
import org.mybatis.guice.transactional.Transactional;

@Singleton
public class FirmRequestServiceImpl implements FirmRequestService {

    private static final int OFFER_EXPIRATION_MINUTES = 5;
    private final FirmRequestMapper requests;
    private final FirmService firms;
    private final FirmStaffService staff;
    private final FirmAccountService accounts;
    private final Clock clock;

    @Inject
    public FirmRequestServiceImpl(
            FirmRequestMapper requests, FirmService firms, FirmStaffService staff, FirmAccountService accounts) {
        // System default zone, not UTC: expires_at is a wall-clock DATETIME that the
        // mapper compares against the database's NOW(), so it must stay in the JVM's
        // local time exactly as before this seam existed. (That coupling — correct only
        // while the server JVM and the DB session share a time zone — is pre-existing.)
        this(requests, firms, staff, accounts, Clock.systemDefaultZone());
    }

    /** Test seam: pins "now" so offer/transfer expiry times are deterministic. */
    FirmRequestServiceImpl(
            FirmRequestMapper requests,
            FirmService firms,
            FirmStaffService staff,
            FirmAccountService accounts,
            Clock clock) {
        this.requests = requests;
        this.firms = firms;
        this.staff = staff;
        this.accounts = accounts;
        this.clock = clock;
    }

    @Override
    public ExpiryResult expireStale() {
        int transfers = requests.expireStaleTransfers();
        int invites = requests.expireStaleInvites();
        return new ExpiryResult(transfers, invites);
    }

    @Override
    public void offerEmployment(String firmName, UUID targetId, UUID actorId) {
        offerEmployment(firms.getFirmByNameOrId(firmName), targetId, actorId);
    }

    @Override
    public void offerEmployment(int firmId, UUID targetId, UUID actorId) {
        offerEmployment(firms.getFirmById(firmId), targetId, actorId);
    }

    private void offerEmployment(Firm firm, UUID targetId, UUID actorId) {
        LocalDateTime expiresAt = LocalDateTime.now(clock).plusMinutes(OFFER_EXPIRATION_MINUTES);

        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        if (!staff.hasPermission(firm.getFirmId(), actorId, RolePermission.STAFF_INVITE)) {
            throw new NoPermissionException("You do not have permission to do this.");
        }

        if (staff.isEmployedBy(firm.getFirmId(), targetId)) {
            throw new BadCommandException("This user is already employed.");
        }

        if (targetId.equals(actorId)) {
            throw new BadCommandException("You cannot do this to yourself.");
        }

        if (firms.isProprietor(firm.getFirmId(), targetId)) {
            throw new BadCommandException("The proprietor can't be employed by their own firm.");
        }

        if (requests.hasPendingJobOffer(firm.getFirmId(), targetId.toString())) {
            throw pendingInviteExists(firm);
        }

        // An invite that lapsed unanswered stays PENDING until the periodic expiry job
        // runs: the guard above ignores it, but it still holds the one-pending-invite
        // unique slot. Expire it now so the re-offer isn't rejected by the database.
        requests.expireStaleInvite(firm.getFirmId(), targetId.toString());

        int rowsAffected;
        try {
            rowsAffected = requests.createInvite(firm.getFirmId(), targetId.toString(), actorId.toString(), expiresAt);
        } catch (PersistenceException ex) {
            // Lost a race with a concurrent offer to the same player: same outcome as
            // the guard above, not a raw database error.
            if (ex.getCause() instanceof SQLIntegrityConstraintViolationException) {
                throw pendingInviteExists(firm);
            }
            throw ex;
        }

        if (rowsAffected != 1) {
            throw new InternalException("Internal exception occurred while trying to offer employment.");
        }
    }

    private static BadCommandException pendingInviteExists(Firm firm) {
        return new BadCommandException("This player already has a pending invite to " + firm.getDisplayName()
                + ". Wait for them to accept it, or rescind it first with /firm offer rescind "
                + firm.getDisplayName() + " <player>.");
    }

    @Override
    public void rescindEmploymentOffer(String firmName, UUID playerId, UUID actorId) {
        rescindEmploymentOffer(firms.getFirmByNameOrId(firmName), playerId, actorId);
    }

    @Override
    public void rescindEmploymentOffer(int firmId, UUID playerId, UUID actorId) {
        rescindEmploymentOffer(firms.getFirmById(firmId), playerId, actorId);
    }

    private void rescindEmploymentOffer(Firm firm, UUID playerId, UUID actorId) {
        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        if (!staff.hasPermission(firm.getFirmId(), actorId, RolePermission.STAFF_RESCIND)) {
            throw new NoPermissionException("You do not have permission to do this.");
        }

        if (staff.isEmployedBy(firm.getFirmId(), playerId)) {
            throw new BadCommandException("This user is already employed.");
        }

        if (playerId.equals(actorId)) {
            throw new BadCommandException("You cannot do this to yourself.");
        }

        if (!requests.hasPendingJobOffer(firm.getFirmId(), playerId.toString())) {
            throw new BadCommandException("This user does not have a pending offer.");
        }

        int rows = requests.rescindInvite(firm.getFirmId(), playerId.toString());
        if (rows != 1) {
            throw new InternalException("Failed to rescind invite, was there a pending invite to begin with?");
        }
    }

    @Override
    public void acceptEmploymentOffer(String firmName, UUID playerId, UUID actorId) {
        acceptEmploymentOffer(firms.getFirmByNameOrId(firmName), playerId, actorId);
    }

    @Override
    public void acceptEmploymentOffer(int firmId, UUID playerId, UUID actorId) {
        acceptEmploymentOffer(firms.getFirmById(firmId), playerId, actorId);
    }

    private void acceptEmploymentOffer(Firm firm, UUID playerId, UUID actorId) {
        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Only the offer's target may accept it. Without this, the public API
        // (RequestApi.acceptOffer) would let any caller accept a pending offer
        // on another player's behalf (ADT-34).
        if (!actorId.equals(playerId)) {
            throw new NoPermissionException("You can only accept your own employment offer.");
        }

        if (!requests.hasPendingJobOffer(firm.getFirmId(), playerId.toString())) {
            throw new BadCommandException("This user does not have a pending offer.");
        }

        // Lock the invite row
        String inviterStr = requests.lockPendingInviter(firm.getFirmId(), playerId.toString());
        if (inviterStr == null) {
            throw new BadCommandException("No valid invite to accept.");
        }
        UUID inviter = UUID.fromString(inviterStr);

        // The offer is contingent on the inviter still holding hiring authority
        // (ADT-70): re-check that the inviter still has STAFF_INVITE — the same permission
        // offerEmployment required. An admin who was demoted, removed, or left the
        // firm after sending the invite can no longer hire, so the offer is no
        // longer valid. We leave the row pending (don't reject) so it becomes
        // acceptable again if a valid admin's authority is restored, or expires.
        if (!staff.hasPermission(firm.getFirmId(), inviter, RolePermission.STAFF_INVITE)) {
            throw new BadCommandException("This offer is no longer valid — the person who invited you no longer has "
                    + "permission to hire for this firm.");
        }

        // Flip status
        int updated = requests.acceptInvite(firm.getFirmId(), playerId.toString());
        if (updated != 1) {
            throw new InternalException("Failed to accept invite after lock.");
        }

        staff.hireEmployeeFromInvite(firm.getFirmId(), playerId, inviter);
    }

    @Override
    public void rejectEmploymentOffer(String firmName, UUID playerId, UUID actorId) {
        rejectEmploymentOffer(firms.getFirmByNameOrId(firmName), playerId, actorId);
    }

    @Override
    public void rejectEmploymentOffer(int firmId, UUID playerId, UUID actorId) {
        rejectEmploymentOffer(firms.getFirmById(firmId), playerId, actorId);
    }

    private void rejectEmploymentOffer(Firm firm, UUID playerId, UUID actorId) {
        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Only the offer's target may reject it (ADT-34) — mirrors accept.
        if (!actorId.equals(playerId)) {
            throw new NoPermissionException("You can only reject your own employment offer.");
        }

        if (!requests.hasPendingJobOffer(firm.getFirmId(), playerId.toString())) {
            throw new BadCommandException("This user does not have a pending offer.");
        }

        int rows = requests.rejectInvite(firm.getFirmId(), playerId.toString());
        if (rows != 1) {
            throw new InternalException("Failed to reject invite (not pending or already expired).");
        }
    }

    @Override
    public String beginTransferProprietorship(String firmName, UUID newProprietorId, UUID actorId) {
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Only the current proprietor may initiate a transfer of their firm.
        // Without this any holder of business.transfer.begin could spawn
        // transfer requests against firms they don't own.
        if (!firm.getProprietorUuid().equalsIgnoreCase(actorId.toString())) {
            throw new NoPermissionException("Only the current proprietor can transfer a firm.");
        }

        if (newProprietorId.equals(actorId)) {
            throw new BadCommandException("You cannot do this to yourself.");
        }

        // A transfer that lapsed unanswered stays active until the periodic expiry job
        // runs, holding the one-active-transfer slot while being impossible to cancel.
        // Expire it now so the proprietor isn't told to cancel a request they can't.
        requests.expireStaleTransfer(firm.getFirmId());

        String code = random32();
        try {
            requests.createTransferRequest(
                    firm.getFirmId(),
                    newProprietorId.toString(),
                    code,
                    LocalDateTime.now(clock).plusMinutes(OFFER_EXPIRATION_MINUTES));
        } catch (PersistenceException ex) {
            if (ex.getCause() instanceof SQLIntegrityConstraintViolationException) {
                throw new BadCommandException(
                        "You already have a pending transfer request. Cancel the previous or wait for it to be approved.");
            }
            // Any other persistence failure means the request was NOT stored —
            // don't return a code for a transfer that doesn't exist (ADT-56).
            throw new InternalException("Failed to create the transfer request. Please try again.");
        }
        return code;
    }

    @Override
    public boolean confirmTransferProprietorship(String firmName, UUID newProprietorId, String code, UUID actorId) {
        Firm firm = firms.getFirmByNameOrId(firmName);

        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Only the current proprietor can confirm the transfer they began.
        // The token is a soft secret, but defense-in-depth keeps anyone with
        // the `business.transfer.confirm` permission and a leaked code from
        // hijacking ownership.
        if (!firm.getProprietorUuid().equalsIgnoreCase(actorId.toString())) {
            throw new NoPermissionException("Only the current proprietor can confirm a transfer.");
        }

        int rows = requests.confirmTransfer(firm.getFirmId(), newProprietorId.toString(), code);
        return rows > 0;
    }

    @Override
    public void cancelTransferProprietorship(String firmName, UUID newProprietorId, UUID actorId) {
        Firm firm = firms.getFirmByNameOrId(firmName);

        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Only the proprietor who began the transfer may cancel it. Without this,
        // anyone with the cancel permission could tear down a legitimate pending
        // ownership transfer for a firm they don't own (griefing) (ADT-34).
        if (!firm.getProprietorUuid().equalsIgnoreCase(actorId.toString())) {
            throw new NoPermissionException("Only the current proprietor can cancel a transfer.");
        }

        if (requests.rejectTransfer(firm.getFirmId(), newProprietorId.toString()) < 1) {
            throw new BadCommandException("There is no open ownership transfer to that player for this firm.");
        }
    }

    /**
     * @return the <em>previous</em> proprietor (captured before the handover) so
     *         callers can notify the outgoing owner, with the number of API keys revoked. Read up front rather than
     *         from the now-stale local firm after the update (ADT-56).
     */
    // Atomic: the proprietor handover and the treasury-account reassignment must
    // commit or roll back together. Before this was transactional, a failure in
    // reassignAccountsToNewProprietor (e.g. a stale firm_accounts row whose
    // account no longer resolves in Treasury) left the just-committed proprietor
    // change in place with the account owner/authorizers still on the previous
    // owner — the new proprietor was locked out of the firm's money. Wrapping the
    // method rolls the proprietor change back on any such failure so the transfer
    // fails cleanly and can be retried, never stranding the account (PAR-141).
    // (Treasury writes are cross-plugin IPC and can't enrol in this JDBC
    // transaction, but the common failure — the first reassignOwner throwing —
    // occurs before any Treasury write, so rollback is clean.)
    @Transactional
    @Override
    public TransferCompletion completeTransferProprietorship(String firmName, UUID newProprietorId) {
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Captured before updateProprietor so the returned value is unambiguous.
        UUID previousProprietor = UUID.fromString(firm.getProprietorUuid());

        // The incoming proprietor is held to the same ownership cap as firm creation.
        firms.requireOwnedFirmCapacity(newProprietorId);

        // Gate on a CONFIRMED transfer: acceptTransfer only flips a CONFIRMED,
        // non-expired request to ACCEPTED and returns 1. If there is none for
        // this new proprietor, refuse — otherwise updateProprietor would hand
        // the firm over with no began/confirmed transfer at all (firm theft).
        if (requests.acceptTransfer(firm.getFirmId(), newProprietorId.toString()) != 1) {
            throw new BadCommandException("No confirmed proprietorship transfer to accept for this firm.");
        }

        if (staff.isEmployedBy(firm.getFirmId(), newProprietorId)) {
            staff.resignFromFirm(firmName, newProprietorId);
        }

        // A consented transfer ends the outgoing proprietor's own employment too, as
        // the admin transfer does, so the roster and the access to the firm's
        // accounts both follow the new ownership (ADT-240). Other employees are not
        // touched.
        if (staff.isEmployedBy(firm.getFirmId(), previousProprietor)) {
            staff.resignFromFirm(firm.getFirmId(), previousProprietor);
        }

        firms.updateProprietor(firm.getFirmId(), newProprietorId);

        // Reflect the ownership change in Treasury: hand the firm's accounts to
        // the new proprietor and re-sync access. Done after updateProprietor so
        // the sync derives the new proprietor as owner. Without this the new
        // owner is locked out of the firm's accounts and the previous owner
        // keeps owner-level access (PAR-141).
        accounts.reassignAccountsToNewProprietor(firm.getFirmId(), newProprietorId);

        // The previous proprietor's firm API keys end with their ownership, in the same
        // transaction as the handover (ADT-234).
        int revokedKeys = requests.revokeBusinessKeysIssuedBy(firm.getFirmId(), previousProprietor.toString());

        return new TransferCompletion(previousProprietor, revokedKeys);
    }

    /**
     * @return the current proprietor (unchanged — a rejection performs no
     *         handover) so callers can notify them their transfer was declined.
     */
    @Override
    public UUID rejectTransferProprietorship(String firmName, UUID newProprietorId, UUID actorId) {
        Firm firm = firms.getFirmByNameOrId(firmName);
        if (firm == null) {
            throw new NotFoundException("Firm not found.");
        }

        // Only the prospective new proprietor may decline the transfer addressed
        // to them. Without this, anyone could reject a pending transfer on the
        // target's behalf (ADT-34).
        if (!actorId.equals(newProprietorId)) {
            throw new NoPermissionException("You can only reject a transfer addressed to you.");
        }

        if (requests.rejectTransfer(firm.getFirmId(), newProprietorId.toString()) < 1) {
            throw new BadCommandException("There is no open ownership transfer addressed to you for this firm.");
        }
        return UUID.fromString(firm.getProprietorUuid());
    }
}
