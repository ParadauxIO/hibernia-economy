package io.paradaux.business.services.impl;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import io.paradaux.business.internal.model.Firm;
import io.paradaux.business.internal.model.directdebit.DirectDebitMandate;
import io.paradaux.business.mappers.DirectDebitMapper;
import io.paradaux.business.mappers.FirmMapper;
import io.paradaux.business.mappers.FirmRequestMapper;
import io.paradaux.business.mappers.FirmStaffMapper;
import io.paradaux.hibernia.framework.exceptions.BadCommandException;
import io.paradaux.hibernia.framework.utils.StringUtils;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.mybatis.guice.transactional.Transactional;

/** Separate Guice transaction boundary: no Treasury or chat side effects before commit. */
@Singleton
public class FirmOwnershipService {
    private final FirmMapper firms;
    private final FirmStaffMapper staff;
    private final FirmRequestMapper requests;
    private final DirectDebitMapper mandates;

    @Inject
    public FirmOwnershipService(
            FirmMapper firms, FirmStaffMapper staff, FirmRequestMapper requests, DirectDebitMapper mandates) {
        this.firms = firms;
        this.staff = staff;
        this.requests = requests;
        this.mandates = mandates;
    }

    /** Outcome of {@link #handover}: the owner the firm had, and the keys revoked with that ownership. */
    public record Handover(UUID previousOwner, int revokedKeys) {}

    /** Outcome of {@link #disband}: whether this call archived the firm, and the mandates it cancelled. */
    public record DisbandOutcome(boolean archived, List<DirectDebitMandate> cancelledMandates) {}

    /** Admin ownership change: the shared handover plus the audit row. */
    @Transactional
    public void transfer(int firmId, UUID newOwner, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        Handover done = handover(firmId, newOwner, actor, actor);
        requests.recordAdminOverride(
                firmId, done.previousOwner().toString(), newOwner.toString(), actor.toString(), StringUtils.random32());
    }

    /**
     * The one ownership handover, used by the admin transfer and by a completed consent
     * transfer (ADT-303): sets the proprietor, ends employment for both the incoming and
     * the outgoing proprietor (keeping the history rows, attributed to {@code actor}),
     * cancels any other in-flight transfer, and revokes the outgoing proprietor's firm
     * API keys (ADT-234). Other staff are untouched. Joins the caller's transaction.
     */
    @Transactional
    public Handover handover(int firmId, UUID newOwner, UUID actor) {
        return handover(firmId, newOwner, actor, actor);
    }

    /**
     * The handover of a completed consent transfer: the incoming owner ends their own
     * employment, and the outgoing owner's employment ends in their own name.
     */
    @Transactional
    public Handover consentHandover(int firmId, UUID newOwner) {
        return handover(firmId, newOwner, newOwner, null);
    }

    /**
     * @param incomingEndedBy recorded as having ended the incoming owner's employment
     * @param outgoingEndedBy recorded as having ended the outgoing owner's employment;
     *     {@code null} records the outgoing owner themself
     */
    private Handover handover(int firmId, UUID newOwner, UUID incomingEndedBy, UUID outgoingEndedBy) {
        Objects.requireNonNull(newOwner, "newOwner");
        Objects.requireNonNull(incomingEndedBy, "incomingEndedBy");
        Firm current = firms.lockFirm(firmId);
        if (current == null || Boolean.TRUE.equals(current.getArchived())) {
            throw new BadCommandException("Cannot transfer ownership of an archived or missing firm.");
        }
        Firm update = new Firm();
        update.setFirmId(firmId);
        update.setProprietorUuid(newOwner.toString());
        if (firms.updateFirm(update) == 0) {
            throw new BadCommandException("Cannot transfer ownership of an archived or missing firm.");
        }
        staff.endCurrentEmployment(firmId, newOwner.toString(), incomingEndedBy.toString());
        staff.endCurrentEmployment(
                firmId,
                current.getProprietorUuid(),
                outgoingEndedBy == null ? current.getProprietorUuid() : outgoingEndedBy.toString());
        requests.cancelActiveTransfers(firmId);
        int revoked = requests.revokeBusinessKeysIssuedBy(firmId, current.getProprietorUuid());
        return new Handover(UUID.fromString(current.getProprietorUuid()), revoked);
    }

    /**
     * Marks the firm disbanded, revokes its BUSINESS API keys and ends what hangs off
     * the firm (current employment, pending invites, in-flight ownership transfers and
     * open direct-debit mandates) in one transaction (ADT-234, ADT-302).
     *
     * @return whether this call archived the firm (the archive guard matched no row
     *         otherwise, and nothing is revoked) and the mandates it cancelled
     */
    @Transactional
    public DisbandOutcome disband(int firmId, String expectedOwner, UUID actor) {
        Objects.requireNonNull(actor, "actor");
        if (firms.archiveFirm(firmId, expectedOwner) == 0) {
            return new DisbandOutcome(false, List.of());
        }
        firms.revokeAllBusinessKeys(firmId);
        staff.endAllCurrentEmployment(firmId, actor.toString());
        requests.cancelPendingInvites(firmId);
        requests.cancelActiveTransfers(firmId);
        // Captured before the bulk update so the payers can be told after the commit.
        List<DirectDebitMandate> open = List.copyOf(mandates.listOpenForFirm(firmId));
        mandates.endOpenForFirm(firmId, actor.toString(), "Firm disbanded", LocalDateTime.now(ZoneOffset.UTC));
        return new DisbandOutcome(true, open);
    }
}
